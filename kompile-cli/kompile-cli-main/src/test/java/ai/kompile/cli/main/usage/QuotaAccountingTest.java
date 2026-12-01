package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.OAuthCredentialIdentity;
import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow.RequestAuth;
import ai.kompile.cli.main.chat.ChatSessionMetrics;
import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.VendorUsageService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@TemporaryUserHome
class QuotaAccountingTest {
    private static final String ORG = "8bc463a6-0000-4000-8000-000000000001";
    private static final String ACCOUNT = "3f2a91c0-0000-4000-8000-000000000002";
    @TempDir Path temp;

    @Test
    void theChatIsHandedTheRoutesNewestReadingEvenWhenAnotherProcessTookIt() throws Exception {
        ChatConfig claude = mock(ChatConfig.class);
        when(claude.getProvider()).thenReturn("anthropic");
        when(claude.isClaudeCliNative()).thenReturn(true);
        when(claude.getModel()).thenReturn("claude-opus-5-5");
        Path journal = temp.resolve("readings.jsonl");
        String route = QuotaSampler.route(claude, UsageAccounts.CLAUDE);
        QuotaReading taken = new QuotaReading(Instant.now().minusSeconds(5), UsageAccounts.CLAUDE, route,
                UsageAccounts.claude(ORG, ACCOUNT), "max", "claude-opus-5-5",
                List.of(new QuotaReading.Window("7-day window", 48, null)));
        QuotaReadingJournal.append(journal, taken);

        // A reading this recent is not retaken (the service is never reached), but the chat still gets it.
        List<QuotaReading> handed = new ArrayList<>();
        new QuotaSampler(null, journal, Clock.systemUTC()).sampleNow(claude, null, handed::add);
        assertEquals(List.of(taken), handed);
    }

    @Test
    void theLiveChatShowsThePlansOwnQuotaAndLeavesItsListPriceOutOfTheDollars() {
        String plan = UsageAccounts.claude(ORG, ACCOUNT);
        ChatSessionMetrics metrics = new ChatSessionMetrics("live-quota");
        metrics.setProvider("anthropic");
        metrics.setModel("claude-opus-4-5");
        metrics.setUsageAccount(plan);
        metrics.recordTokenUsage(1000, 100, 0, 0);
        assertTrue(metrics.compactTokenSummary().contains("$"), "before a reading the account is not known to be a plan");

        Instant reset = Instant.now().plus(Duration.ofDays(2));
        metrics.setQuotaReading(new QuotaReading(Instant.now(), UsageAccounts.CLAUDE, "r", plan, "max", "claude-opus-4-5",
                List.of(new QuotaReading.Window("5-hour window", 12, null), new QuotaReading.Window("7-day window", 48, reset))));
        String summary = metrics.compactTokenSummary();
        assertTrue(summary.contains("max 5-hour 12% · 7-day 48% · 7-day resets "), summary);
        assertFalse(summary.contains("$"), "a subscription is not billed per token: " + summary);

        // A subagent on an API key in the same chat is charged per token: only its dollars show.
        String key = UsageAccounts.apiKey("anthropic", "sk-ant-live-quota");
        metrics.setUsageAccount(key);
        metrics.recordTokenUsage(1000, 100, 0, 0);
        assertTrue(metrics.costSummary().startsWith(String.format(Locale.ROOT, "$%.4f", 1000 * 5 / 1e6 + 100 * 25 / 1e6)),
                metrics.costSummary());
        assertFalse(metrics.compactTokenSummary().contains("48%"), "another account's quota is not shown for this one");
    }

    @ParameterizedTest
    @ValueSource(strings = {"native", "agy", "antigravity"})
    void agySamplingSpacesByFiveMinutesReusesRecentCacheAndRefreshesWhenDueOrExplicit(String mode) throws Exception {
        ChatConfig agy = mock(ChatConfig.class);
        when(agy.getProvider()).thenReturn("gemini");
        when(agy.getModel()).thenReturn("gemini-test");
        if ("native".equals(mode)) {
            when(agy.isAgyCliNative()).thenReturn(true);
        } else {
            when(agy.getChatMode()).thenReturn("passthrough");
            when(agy.getPassthroughAgent()).thenReturn(mode);
        }
        assertEquals(QuotaSampler.AGY_SPACING, QuotaSampler.spacing(UsageAccounts.GEMINI));
        Instant now = Instant.parse("2026-11-28T12:00:00Z");
        Path journal = temp.resolve("agy-readings-" + mode + ".jsonl");
        String route = QuotaSampler.route(agy, UsageAccounts.GEMINI);
        QuotaReading recent = new QuotaReading(now.minusSeconds(120), UsageAccounts.GEMINI, route,
                "gemini:agy-test-account", null, "gemini-test",
                List.of(new QuotaReading.Window("Gemini Models 5-hour window", 12.5, null)));
        QuotaReading fresh = new QuotaReading(now, UsageAccounts.GEMINI, route,
                "gemini:agy-test-account", null, "gemini-test",
                List.of(new QuotaReading.Window("Gemini Models 5-hour window", 15.25, null)));
        QuotaReadingJournal.append(journal, recent);

        List<ChatConfig> lookups = new ArrayList<>();
        QuotaSampler sampler = QuotaSampler.withLookup(config -> {
            lookups.add(config);
            return new VendorUsageService.Report(VendorUsageService.Status.AVAILABLE, "refreshed", fresh);
        }, journal, Clock.fixed(now, ZoneOffset.UTC));

        // Within AGY_SPACING (5m): background sampling reuses the journaled reading without spawning agy.
        List<QuotaReading> handed = new ArrayList<>();
        sampler.sampleNow(agy, null, handed::add);
        assertEquals(List.of(recent), handed, "reading within AGY_SPACING is reused without spawning agy");
        assertTrue(lookups.isEmpty(), "must not spawn agy within AGY_SPACING");

        // Explicit /usage past USAGE_REUSE (60s) refreshes and journals immediately.
        assertEquals(fresh, sampler.report(agy).reading());
        assertEquals(List.of(agy), lookups);
        assertEquals(fresh, QuotaReadingJournal.latest(journal, route));

        // Past AGY_SPACING (5m): background sampling takes a fresh reading safely.
        Instant later = now.plus(QuotaSampler.AGY_SPACING).plusSeconds(1);
        QuotaReading next = new QuotaReading(later, UsageAccounts.GEMINI, route,
                "gemini:agy-test-account", null, "gemini-test",
                List.of(new QuotaReading.Window("Gemini Models 5-hour window", 18.75, null)));
        List<QuotaReading> refreshed = new ArrayList<>();
        QuotaSampler.withLookup(config -> {
            lookups.add(config);
            return new VendorUsageService.Report(VendorUsageService.Status.AVAILABLE, "refreshed", next);
        }, journal, Clock.fixed(later, ZoneOffset.UTC)).sampleNow(agy, null, refreshed::add);
        assertEquals(List.of(next), refreshed);
        assertEquals(2, lookups.size());
    }

    @Test
    void anOldReadingSaysWhenItWasTaken() {
        Instant at = Instant.parse("2026-11-23T09:00:00Z");
        QuotaReading reading = new QuotaReading(at, UsageAccounts.CLAUDE, null, null, null,
                List.of(new QuotaReading.Window("7-day window", 48, null)));
        assertEquals("quota 7-day 48%", reading.liveSummary(ZoneOffset.UTC, at.plusSeconds(60)));
        assertEquals("quota 7-day 48% (as of 09:00)",
                reading.liveSummary(ZoneOffset.UTC, at.plus(Duration.ofHours(1))));
        assertEquals("", new QuotaReading(at, "zai", null, null, null, List.of()).liveSummary(ZoneOffset.UTC, at));
    }

    @Test
    void accountKeysAreStableOpaqueAndNamedByTheVendorsOwnIds() {
        String claude = UsageAccounts.claude(ORG, ACCOUNT);
        assertTrue(claude.matches("claude:[0-9a-f]{16}"), claude);
        assertEquals(claude, UsageAccounts.claude(ORG.toUpperCase(), " " + ACCOUNT + " "), "case and padding do not split an account");
        assertNotEquals(claude, UsageAccounts.claude("fb0c4f53-0000-4000-8000-000000000003", ACCOUNT),
                "the same person in another organization is another quota");
        assertFalse(claude.contains(ORG.substring(0, 8)) || claude.contains(ACCOUNT.substring(0, 8)));
        assertNull(UsageAccounts.claude(ORG, null));

        String claims = Base64.getUrlEncoder().withoutPadding().encodeToString(
                "{\"https://api.openai.com/auth\":{\"chatgpt_account_id\":\"ws-1\",\"chatgpt_user_id\":\"u-1\"}}"
                        .getBytes(StandardCharsets.UTF_8));
        String codex = UsageAccounts.codexFromToken("e30." + claims + ".sig", null);
        assertEquals(UsageAccounts.codex("ws-1", "u-1"), codex);
        // A refreshed token carries the same ids: the account does not change with the token.
        String refreshed = Base64.getUrlEncoder().withoutPadding().encodeToString(
                "{\"exp\":2,\"https://api.openai.com/auth\":{\"chatgpt_account_id\":\"ws-1\",\"chatgpt_user_id\":\"u-1\"}}"
                        .getBytes(StandardCharsets.UTF_8));
        assertEquals(codex, UsageAccounts.codexFromToken("e30." + refreshed + ".sig2", null));
        assertEquals(UsageAccounts.codex("ws-1", ""), UsageAccounts.codexFromToken("opaque", "ws-1"),
                "an opaque token falls back to the account header the route sends");

        String key = UsageAccounts.apiKey("zai", "secret-key");
        assertTrue(UsageAccounts.isKey(key));
        assertFalse(key.contains("secret"));
        assertEquals(key, UsageAccounts.offline("zai", RequestAuth.apiKey("secret-key")));
        assertEquals(UsageAccounts.apiKey("opencode-go", "secret-key"),
                UsageAccounts.offline("opencode-go", RequestAuth.apiKey("secret-key")));
        // Every vendor's API key is its own account, quota reader or not.
        assertEquals(UsageAccounts.apiKey("anthropic", "secret-key"),
                UsageAccounts.offline("anthropic", RequestAuth.apiKey("secret-key")));
        assertEquals(UsageAccounts.apiKey("openai", "secret-key"),
                UsageAccounts.offline("openai", RequestAuth.apiKey("secret-key")));
        assertNotEquals(UsageAccounts.offline("openai", RequestAuth.apiKey("secret-key")),
                UsageAccounts.offline("openai", RequestAuth.apiKey("other-key")), "another key is another account");
        assertNull(UsageAccounts.offline("gemini", RequestAuth.oauth("access-token", null, Map.of())),
                "an OAuth login with no id offline is not keyed by its rotating token");
        assertEquals("claude " + claude.substring(7, 15), UsageAccounts.label(claude));
        assertTrue(UsageAccounts.label(key).startsWith("zai key "));
    }

    @Test
    void readingsRoundTripAndSpaceByRouteAcrossProcesses() throws Exception {
        Path file = temp.resolve("usage/quota-readings.jsonl");
        Instant at = Instant.parse("2026-11-22T00:00:00Z");
        QuotaReading reading = new QuotaReading(at, "claude", "route:1", "claude:abc", "max",
                List.of(new QuotaReading.Window("5-hour window", 12.5, at.plusSeconds(3600)),
                        new QuotaReading.Window("7-day window", 40, null)));
        QuotaReadingJournal.append(file, reading);
        Files.writeString(file, "not json\n", StandardOpenOption.APPEND);
        QuotaReadingJournal.append(file, reading.withRoute("route:2"));

        List<QuotaReading> read = QuotaReadingJournal.read(file, at.minusSeconds(1), at.plusSeconds(1));
        assertEquals(List.of(reading, reading.withRoute("route:2")), read);
        assertTrue(QuotaReadingJournal.recent(file, "route:1", at.plusSeconds(10), Duration.ofSeconds(30)));
        assertFalse(QuotaReadingJournal.recent(file, "route:1", at.plusSeconds(31), Duration.ofSeconds(30)));
        assertFalse(QuotaReadingJournal.recent(file, "route:3", at.plusSeconds(10), Duration.ofSeconds(30)));
    }

    @Test
    void aReadingIsTaggedWithTheModelItWasTakenOnAndThatSurvivesTheJournal() throws Exception {
        Path file = temp.resolve("usage/with-model.jsonl");
        Instant at = Instant.parse("2026-11-22T00:00:00Z");
        QuotaReading reading = new QuotaReading(at, "claude", "route:1", "claude:abc", "max",
                List.of(new QuotaReading.Window("7-day window", 40, null))).withModel("claude-opus-5-5");
        assertEquals("claude-opus-5-5", reading.model());
        QuotaReadingJournal.append(file, reading);

        List<QuotaReading> read = QuotaReadingJournal.read(file, at.minusSeconds(1), at.plusSeconds(1));
        assertEquals(1, read.size());
        assertEquals("claude-opus-5-5", read.get(0).model(), "the model round-trips through the journal");
        assertEquals(reading, read.get(0));
    }

    @Test
    void eachTurnRunsOnItsCredentialOrganizationAndOwnerLinesOnlyPairOrganizationsWithAccounts() throws Exception {
        Path config = temp.resolve("claude");
        Path log = Files.createDirectories(config.resolve("projects/-work-alpha")).resolve("sess-1.jsonl");
        // Another session created on a third login: its first owner line pairs that organization.
        String otherOrg = "8354cc6c-0000-4000-8000-000000000004";
        String otherAccount = "0162174b-0000-4000-8000-000000000005";
        Files.writeString(log.resolveSibling("sess-0.jsonl"), "{\"type\":\"session-owner\",\"accountUuid\":\""
                + otherAccount + "\",\"organizationUuid\":\"" + otherOrg + "\"}\n");
        ClaudeSessionOwner owner = new ClaudeSessionOwner(config);
        assertNull(owner.account("sess-1"), "no log yet");

        // A fresh tracker (the log appeared after the first look) reads it from the start.
        owner = new ClaudeSessionOwner(config);
        Files.writeString(log, "{\"type\":\"session-owner\",\"accountUuid\":\"" + ACCOUNT + "\",\"organizationUuid\":\""
                + ORG + "\",\"sessionId\":\"sess-1\"}\n{\"type\":\"user\",\"message\":\"hi\"}\n");
        assertEquals(UsageAccounts.claude(ORG, ACCOUNT), owner.account("sess-1"));

        // Only appended bytes are read; a partial line waits for its newline.
        Files.writeString(log, "{\"type\":\"attachment\",\"attachment\":{\"type\":\"credential_org\",\"organizationUuid\":\""
                + "fb0c4f53-0000-4000-8000-000000000003\"}}", StandardOpenOption.APPEND);
        assertEquals(UsageAccounts.claude(ORG, ACCOUNT), owner.account("sess-1"));
        Files.writeString(log, "\n", StandardOpenOption.APPEND);
        assertNull(owner.account("sess-1"), "an organization no log pairs: unknown until an owner line pairs it");

        Files.writeString(log, "{\"type\":\"session-owner\",\"accountUuid\":\"" + ACCOUNT
                + "\",\"organizationUuid\":\"fb0c4f53-0000-4000-8000-000000000003\"}\n", StandardOpenOption.APPEND);
        assertEquals(UsageAccounts.claude("fb0c4f53-0000-4000-8000-000000000003", ACCOUNT), owner.account("sess-1"));

        // Owner lines repeat the login the session was created on; after a credential_org they no longer decide.
        Files.writeString(log, "{\"type\":\"session-owner\",\"accountUuid\":\"" + ACCOUNT + "\",\"organizationUuid\":\""
                + ORG + "\"}\n", StandardOpenOption.APPEND);
        assertEquals(UsageAccounts.claude("fb0c4f53-0000-4000-8000-000000000003", ACCOUNT), owner.account("sess-1"),
                "a stale owner line does not move the account back");
        Files.writeString(log, "{\"type\":\"attachment\",\"attachment\":{\"type\":\"credential_org\",\"organizationUuid\":\""
                + otherOrg + "\"}}\n", StandardOpenOption.APPEND);
        assertEquals(UsageAccounts.claude(otherOrg, otherAccount), owner.account("sess-1"),
                "a /login switch to an organization another session's log pairs");
        Instant started = Instant.parse("2026-11-23T10:00:00Z");
        assertNull(owner.confirmedSince(started), "no turn reported its organization since the process started");
        Files.writeString(log, "{\"type\":\"attachment\",\"attachment\":{\"type\":\"credential_org\",\"organizationUuid\":\""
                + otherOrg + "\"},\"timestamp\":\"2026-11-23T10:00:05Z\"}\n", StandardOpenOption.APPEND);
        assertEquals(UsageAccounts.claude(otherOrg, otherAccount), owner.account("sess-1"));
        assertEquals(UsageAccounts.claude(otherOrg, otherAccount), owner.confirmedSince(started),
                "a turn after the start reported the credential the process runs on");
        Files.writeString(log, "{\"type\":\"session-owner\",\"accountUuid\":\"" + ACCOUNT + "\",\"organizationUuid\":\""
                + ORG + "\"}\n", StandardOpenOption.APPEND);
        owner.account("sess-1");
        assertEquals(UsageAccounts.claude(otherOrg, otherAccount), owner.confirmedSince(started),
                "a stale owner line does not unconfirm it");
        assertNull(owner.account("../escape"), "a session id is never a path");
    }

    @Test
    void claudeCodeTelemetryNamesTheAccountItsRequestsAreChargedTo() {
        OtlpUsageMappings.Mapping mapping = new OtlpUsageMappings.Mapping("claude", "claude_code.api_request", List.of(),
                Map.of("accountVendor", "claude", "accountOrganization", "{organization.id}",
                        "accountUser", "{user.account_uuid}"), false, true);
        assertEquals(UsageAccounts.claude(ORG, ACCOUNT), OtlpUsageReceiver.account(mapping,
                Map.of("organization.id", ORG, "user.account_uuid", ACCOUNT)));
        assertNull(OtlpUsageReceiver.account(mapping, Map.of("organization.id", ORG)), "half an identity is none");
        OtlpUsageMappings.Mapping generic = new OtlpUsageMappings.Mapping("genai", null, List.of(), Map.of(), true, false);
        assertNull(OtlpUsageReceiver.account(generic, Map.of("organization.id", ORG, "user.account_uuid", ACCOUNT)));
    }

    @Test
    void chatMetricsStampEachJournaledRequestWithTheRoutesAccount() throws Exception {
        Path journal = TokenUsageJournal.pathFor(temp.resolve("conversations"), "chat-1");
        ChatSessionMetrics metrics = new ChatSessionMetrics("chat-1");
        metrics.setProvider("anthropic");
        metrics.setModel("claude-opus-5-5");
        metrics.enableUsageJournal(journal, temp);
        metrics.setUsageAccount("claude:0123456789abcdef");
        metrics.recordTokenUsage(100, 10, 0, 0);
        metrics.setUsageAccount(null);
        metrics.recordTokenUsage(100, 10, 0, 0);

        List<TokenUsageJournal.Entry> entries = TokenUsageJournal.read(temp.resolve("conversations"), null,
                Instant.EPOCH, Instant.now().plusSeconds(5)).entries();
        assertEquals(2, entries.size());
        assertEquals("claude:0123456789abcdef", entries.get(0).detail().account());
        assertNull(entries.get(1).detail().account());
    }

    @Test
    void anApiKeyRouteWithoutAQuotaReaderStillAttributesItsRequestsToTheKey() {
        ChatConfig anthropic = mock(ChatConfig.class);
        when(anthropic.getProvider()).thenReturn("anthropic");
        when(anthropic.usesKompileCredential()).thenReturn(true);
        when(anthropic.resolveRequestAuth()).thenReturn(RequestAuth.apiKey("sk-ant-test"));
        List<String> accounts = new ArrayList<>();
        // No quota reader: the sampler never reaches the usage service.
        new QuotaSampler(null, temp.resolve("readings.jsonl"), Clock.systemUTC())
                .sampleNow(anthropic, accounts::add);
        assertEquals(List.of(UsageAccounts.apiKey("anthropic", "sk-ant-test")), accounts);

        // A sign-in login is its stored identity (the vendor's account id), never its rotating token.
        ChatConfig geminiLogin = mock(ChatConfig.class);
        when(geminiLogin.getProvider()).thenReturn("gemini");
        when(geminiLogin.usesKompileCredential()).thenReturn(true);
        when(geminiLogin.getAuthenticationMethod()).thenReturn("oauth");
        when(geminiLogin.resolveRequestAuth()).thenReturn(RequestAuth.oauth("ya29.rotating", null, Map.of())
                .withCredential("work", "7:subject:1234567"));
        new QuotaSampler(null, temp.resolve("readings.jsonl"), Clock.systemUTC())
                .sampleNow(geminiLogin, accounts::add);
        assertEquals(UsageAccounts.key("gemini", "", "7:subject:1234567"), accounts.get(1));
        when(geminiLogin.resolveRequestAuth()).thenReturn(RequestAuth.oauth("ya29.refreshed", null, Map.of())
                .withCredential("work", "7:subject:1234567"));
        new QuotaSampler(null, temp.resolve("readings.jsonl"), Clock.systemUTC())
                .sampleNow(geminiLogin, accounts::add);
        assertEquals(accounts.get(1), accounts.get(2), "a refreshed token is the same account");

        ChatConfig noIdentity = mock(ChatConfig.class);
        when(noIdentity.getProvider()).thenReturn("qwen");
        when(noIdentity.usesKompileCredential()).thenReturn(true);
        when(noIdentity.getAuthenticationMethod()).thenReturn("oauth");
        when(noIdentity.resolveRequestAuth()).thenReturn(RequestAuth.oauth("opaque", null, Map.of()));
        new QuotaSampler(null, temp.resolve("readings.jsonl"), Clock.systemUTC())
                .sampleNow(noIdentity, accounts::add);
        assertEquals(3, accounts.size(), "a login that named no identity is not keyed by its token");
        verify(noIdentity).resolveRequestAuth();
    }

    @Test
    void anAgyTurnIsTheGoogleLoginKompileRecordedTheSameAccountAsTheGeminiLoginRoute() throws Exception {
        CredentialStore.create().put("gemini", "work", ManagedCredential.oauth("ya29.recorded", "1//refresh",
                System.currentTimeMillis() + 3_600_000L,
                Map.of("subject", "104512345678901234567", "email", "dev@example.test")), true);
        String identity = OAuthCredentialIdentity.identityKey("gemini", CredentialStore.create().read("gemini", "work"));
        String expected = UsageAccounts.key("gemini", "", identity);
        ChatConfig agy = mock(ChatConfig.class);
        when(agy.getProvider()).thenReturn("gemini");
        when(agy.isAgyCliNative()).thenReturn(true);
        when(agy.credentialProvider()).thenReturn("gemini");
        List<String> accounts = new ArrayList<>();
        QuotaSampler sampler = new QuotaSampler(null, temp.resolve("readings.jsonl"), Clock.systemUTC());

        sampler.sampleNow(agy, accounts::add);
        assertEquals(List.of(expected), accounts);
        // agy reports its own quota windows, so its route is sampled and /usage reuses its readings.
        assertEquals(UsageAccounts.GEMINI, QuotaSampler.vendor(agy));
        assertEquals(expected, UsageAccounts.offline("gemini",
                RequestAuth.oauth("ya29.other", null, Map.of()).withCredential("work", identity)),
                "the Gemini OAuth route bills the same account");

        // agy's own login is on another Google account: not charged to the recorded login. Its
        // active account comes from agy's own login log, with google_accounts.json as the stale
        // fallback; point the agy Gemini dir at a temp home with no logs so the fallback is read.
        Path geminiDir = temp.resolve("gemini");
        Path agyAccounts = geminiDir.resolve("google_accounts.json");
        Files.createDirectories(geminiDir);
        String previous = System.getProperty("kompile.agy.geminiDir");
        System.setProperty("kompile.agy.geminiDir", geminiDir.toString());
        try {
            Files.writeString(agyAccounts, "{\"active\":\"other@example.test\",\"old\":[]}");
            sampler.sampleNow(agy, accounts::add);
            assertEquals(1, accounts.size());
            Files.writeString(agyAccounts, "{\"active\":\"DEV@example.test\",\"old\":[]}");
            sampler.sampleNow(agy, accounts::add);
            assertEquals(List.of(expected, expected), accounts);

            // Handed the stored login (oauth), agy runs on it whichever account its own login has active.
            Files.writeString(agyAccounts, "{\"active\":\"other@example.test\",\"old\":[]}");
            when(agy.effectiveCredentialName()).thenReturn("work");
            sampler.sampleNow(agy, accounts::add);
            assertEquals(List.of(expected, expected, expected), accounts);

            // A stored API key it is handed is keyed like any key route.
            CredentialStore.create().putApiKey("gemini", "studio", "AIza-quota-test", false);
            when(agy.effectiveCredentialName()).thenReturn("studio");
            sampler.sampleNow(agy, accounts::add);
            assertEquals(UsageAccounts.apiKey("gemini", "AIza-quota-test"), accounts.get(3));
        } finally {
            if (previous == null) {
                System.clearProperty("kompile.agy.geminiDir");
            } else {
                System.setProperty("kompile.agy.geminiDir", previous);
            }
        }
    }

    @Test
    void openCodeOnItsOwnLoginIsTheKeyItStoredTheSameAccountAsHandingItThatKey() throws Exception {
        Path auth = temp.resolve("opencode-auth.json");
        Files.writeString(auth, """
                {"opencode-go": {"type": "api", "key": "sk-go-test"},
                 "opencode": {"type": "api", "key": "sk-zen-test"},
                 "github-copilot": {"type": "oauth", "refresh": "r", "access": "a", "expires": 1}}
                """);
        String go = QuotaSampler.openCodeOwnKey("opencode-go/glm-5.2", auth);
        assertEquals(UsageAccounts.apiKey("opencode-go", "sk-go-test"), go);
        // The route that hands opencode a Kompile-stored key reports the same account for that key.
        ChatConfig keyRoute = mock(ChatConfig.class);
        when(keyRoute.getProvider()).thenReturn("opencode");
        when(keyRoute.getAuthenticationMethod()).thenReturn("api-key");
        when(keyRoute.getModel()).thenReturn("opencode-go/glm-5.2");
        when(keyRoute.usesKompileCredential()).thenReturn(true);
        when(keyRoute.resolveRequestAuth()).thenReturn(RequestAuth.apiKey("sk-go-test"));
        List<String> accounts = new ArrayList<>();
        new QuotaSampler(null, temp.resolve("readings.jsonl"), Clock.systemUTC()).sampleNow(keyRoute, accounts::add);
        assertEquals(go, accounts.get(0));

        assertEquals(UsageAccounts.apiKey("opencode", "sk-zen-test"), QuotaSampler.openCodeOwnKey("opencode/glm-5.2", auth));
        assertNull(QuotaSampler.openCodeOwnKey("github-copilot/gpt-6.2-sol", auth), "an OAuth login is not a key");
        assertNull(QuotaSampler.openCodeOwnKey("anthropic/claude-haiku-4-5", auth), "no stored entry, no account");
        assertNull(QuotaSampler.openCodeOwnKey("glm-5.2", auth), "a model with no provider names no entry");
        assertNull(QuotaSampler.openCodeOwnKey("opencode-go/glm-5.2", temp.resolve("absent.json")));
    }

    @Test
    void onlyRoutesWithAQuotaAdapterAreSampledAndRoutesNeverStoreACredentialName() {
        ChatConfig claude = mock(ChatConfig.class);
        when(claude.getProvider()).thenReturn("anthropic");
        when(claude.isClaudeCliNative()).thenReturn(true);
        assertEquals(UsageAccounts.CLAUDE, QuotaSampler.vendor(claude));

        ChatConfig codex = mock(ChatConfig.class);
        when(codex.getProvider()).thenReturn("openai");
        when(codex.getAuthenticationMethod()).thenReturn("oauth");
        assertEquals(UsageAccounts.OPENAI_CODEX, QuotaSampler.vendor(codex));

        ChatConfig apiKey = mock(ChatConfig.class);
        when(apiKey.getProvider()).thenReturn("openai");
        assertNull(QuotaSampler.vendor(apiKey), "an API key has no quota window");

        ChatConfig openCode = mock(ChatConfig.class);
        when(openCode.getProvider()).thenReturn("opencode");
        when(openCode.getAuthenticationMethod()).thenReturn("api-key");
        when(openCode.getModel()).thenReturn("opencode-go/glm-5.2");
        assertEquals("opencode-go", QuotaSampler.vendor(openCode));
        when(openCode.getModel()).thenReturn("opencode/glm-5.2");
        assertNull(QuotaSampler.vendor(openCode), "opencode/ models bill the Console balance, not the Go allowance");
        when(openCode.getModel()).thenReturn("opencode-go/glm-5.2");
        when(openCode.getAuthenticationMethod()).thenReturn(null);
        assertNull(QuotaSampler.vendor(openCode), "on OpenCode's own login the billed key is not Kompile's");

        ChatConfig zai = mock(ChatConfig.class);
        when(zai.getProvider()).thenReturn("zai");
        when(zai.getCredentialName()).thenReturn("work-account@example.test");
        String route = QuotaSampler.route(zai, "zai");
        assertTrue(route.startsWith("route:"), route);
        assertFalse(route.contains("example"));
        when(zai.getCredentialName()).thenReturn("personal");
        assertNotEquals(route, QuotaSampler.route(zai, "zai"), "another credential is another route");
    }

    private static ChatConfig claudeNative() {
        ChatConfig claude = mock(ChatConfig.class);
        when(claude.getProvider()).thenReturn("anthropic");
        when(claude.isClaudeCliNative()).thenReturn(true);
        when(claude.getModel()).thenReturn("claude-opus-5-5");
        return claude;
    }

    @Test
    void usageShowsAFreshReadingAndFallsBackToTheNewestOneWhenTheVendorRateLimits() throws Exception {
        ChatConfig claude = claudeNative();
        Path journal = temp.resolve("readings.jsonl");
        String route = QuotaSampler.route(claude, UsageAccounts.CLAUDE);
        String account = UsageAccounts.claude(ORG, ACCOUNT);
        Instant now = Instant.parse("2026-11-25T09:30:00Z");
        QuotaReading taken = new QuotaReading(now.minusSeconds(20), UsageAccounts.CLAUDE, route, account, "max",
                "claude-opus-5-5", List.of(new QuotaReading.Window("7-day window", 41, Instant.parse("2026-12-01T21:00:00Z"))));
        QuotaReadingJournal.append(journal, taken);

        // Within the reuse window the vendor is not asked again.
        VendorUsageService.Report reused = QuotaSampler.withLookup(c -> fail("a fresh reading is not re-queried"),
                journal, Clock.fixed(now, ZoneOffset.UTC)).report(claude);
        assertEquals(VendorUsageService.Status.AVAILABLE, reused.status());
        assertTrue(reused.text().startsWith("Vendor usage — Claude\n"), reused.text());
        assertTrue(reused.text().contains("7-day window: 41% used, 59% remaining; resets 2026-12-01T21:00:00Z"), reused.text());
        assertTrue(reused.text().contains("Reused: taken 20s ago"), reused.text());
        assertEquals(taken, reused.reading());

        // Older than that, a 429 shows the 429 and the newest reading with the time it was taken.
        Clock later = Clock.fixed(now.plusSeconds(600), ZoneOffset.UTC);
        Instant retry = now.plusSeconds(700);
        VendorUsageService.Report limited = QuotaSampler.withLookup(c -> new VendorUsageService.Report(
                VendorUsageService.Status.ERROR, "Vendor usage — Claude\nUsage query failed (HTTP 429).", null, retry),
                journal, later).report(claude);
        assertEquals(retry, limited.retryAt());
        assertTrue(limited.text().contains("HTTP 429"), limited.text());
        assertTrue(limited.text().contains("Newest reading on this machine, taken " + taken.at()), limited.text());
        assertTrue(limited.text().contains("7-day window: 41% used"), limited.text());

        // A live reading is journaled for the route, like the sampler's.
        QuotaReading live = new QuotaReading(now.plusSeconds(600), UsageAccounts.CLAUDE, null, account, "max",
                List.of(new QuotaReading.Window("7-day window", 42, null)));
        QuotaSampler.withLookup(c -> new VendorUsageService.Report(VendorUsageService.Status.AVAILABLE, "live", live),
                journal, later).report(claude);
        QuotaReading journaled = QuotaReadingJournal.latest(journal, route);
        assertEquals(42, journaled.windows().get(0).usedPercent());
        assertEquals("claude-opus-5-5", journaled.model());
    }

    @Test
    void claudeReadingsAreSpacedPerAccountAcrossTheRoutesSharingALogin() throws Exception {
        ChatConfig direct = claudeNative();
        ChatConfig passthrough = mock(ChatConfig.class);
        when(passthrough.getChatMode()).thenReturn("passthrough");
        when(passthrough.getPassthroughAgent()).thenReturn("claude");
        String directRoute = QuotaSampler.route(direct, UsageAccounts.CLAUDE);
        String passthroughRoute = QuotaSampler.route(passthrough, UsageAccounts.CLAUDE);
        assertNotEquals(directRoute, passthroughRoute);
        String account = UsageAccounts.claude(ORG, ACCOUNT);
        Instant now = Instant.parse("2026-11-25T09:30:00Z");
        Path journal = temp.resolve("readings.jsonl");
        QuotaReadingJournal.append(journal, new QuotaReading(now.minus(Duration.ofMinutes(10)), UsageAccounts.CLAUDE,
                passthroughRoute, account, "max", List.of(new QuotaReading.Window("7-day window", 30, null))));
        QuotaReading recent = new QuotaReading(now.minusSeconds(60), UsageAccounts.CLAUDE, directRoute, account, "max",
                List.of(new QuotaReading.Window("7-day window", 31, null)));
        QuotaReadingJournal.append(journal, recent);

        // The passthrough route's own reading is old, but its account was read a minute ago by the other route.
        List<QuotaReading> handed = new ArrayList<>();
        QuotaSampler.withLookup(c -> fail("the account was read within its spacing"), journal,
                Clock.fixed(now, ZoneOffset.UTC)).sampleNow(passthrough, null, handed::add);
        assertEquals(List.of(recent), handed, "the chat is handed the account's newest reading");

        // Past the Claude spacing, the route is read again.
        List<ChatConfig> asked = new ArrayList<>();
        Instant due = now.minusSeconds(60).plus(QuotaSampler.CLAUDE_SPACING).plusSeconds(1);
        QuotaSampler.withLookup(c -> {
            asked.add(c);
            return new VendorUsageService.Report(VendorUsageService.Status.AVAILABLE, "live", null);
        }, journal, Clock.fixed(due, ZoneOffset.UTC)).sampleNow(passthrough, null, null);
        assertEquals(List.of(passthrough), asked);
        assertEquals(Duration.ofSeconds(30), QuotaSampler.spacing("zai"), "other vendors keep the per-route spacing");
    }

    @Test
    void journalLatestFindsReadingsOlderThanTheTailChunk() throws Exception {
        Path journal = temp.resolve("large-readings.jsonl");
        Instant t0 = Instant.parse("2026-11-28T00:00:00Z");
        QuotaReading agy = new QuotaReading(t0, UsageAccounts.GEMINI, "route:agy-one", "gemini:acct-1", null,
                "gemini-4-hydrogen-high", List.of(new QuotaReading.Window("Gemini Models weekly window", 12.5, null)));
        QuotaReadingJournal.append(journal, agy);
        // Append > 160 KiB of another vendor's readings so the agy reading falls before TAIL_BYTES (128 KiB).
        for (int i = 1; i <= 700; i++) {
            QuotaReadingJournal.append(journal, new QuotaReading(t0.plusSeconds(i * 30L), UsageAccounts.CLAUDE,
                    "route:claude-busy", UsageAccounts.claude(ORG, ACCOUNT), "max", "claude-opus-5-5",
                    List.of(new QuotaReading.Window("7-day window", 40.0, t0.plus(Duration.ofDays(5))),
                            new QuotaReading.Window("5-hour window", 10.0, t0.plus(Duration.ofHours(4))))));
        }
        assertTrue(Files.size(journal) > 150 * 1024, "journal must exceed 128 KiB tail window");
        assertEquals(agy, QuotaReadingJournal.latest(journal, "route:agy-one"));
        assertEquals(agy, QuotaReadingJournal.latestOfAccount(journal, "gemini:acct-1", null));
    }

    @Test
    void samplerDeduplicatesAcrossRoutesByKnownAccountAndReturnsStampedReport() throws Exception {
        ChatConfig routeA = mock(ChatConfig.class);
        when(routeA.getProvider()).thenReturn("zai");
        when(routeA.getAuthenticationMethod()).thenReturn("api-key");
        when(routeA.getCredentialName()).thenReturn("cred-a");
        when(routeA.getModel()).thenReturn("glm-5.3");
        when(routeA.usesKompileCredential()).thenReturn(true);
        when(routeA.resolveRequestAuth()).thenReturn(RequestAuth.apiKey("zai-shared-key"));

        ChatConfig routeB = mock(ChatConfig.class);
        when(routeB.getProvider()).thenReturn("zai");
        when(routeB.getAuthenticationMethod()).thenReturn("api-key");
        when(routeB.getCredentialName()).thenReturn("cred-b");
        when(routeB.getModel()).thenReturn("glm-5.4");
        when(routeB.usesKompileCredential()).thenReturn(true);
        when(routeB.resolveRequestAuth()).thenReturn(RequestAuth.apiKey("zai-shared-key"));

        String account = UsageAccounts.apiKey("zai", "zai-shared-key");
        Instant now = Instant.parse("2026-11-28T10:00:00Z");
        Path journal = temp.resolve("shared-zai.jsonl");
        QuotaSampler samplerA = QuotaSampler.withLookup(c -> new VendorUsageService.Report(
                VendorUsageService.Status.AVAILABLE, "live",
                new QuotaReading(now, "zai", null, account, "pro", List.of(
                        new QuotaReading.Window("Coding plan token quota (5 hours)", 18.0, null)))),
                journal, Clock.fixed(now, ZoneOffset.UTC));
        VendorUsageService.Report report = samplerA.report(routeA);
        assertEquals("glm-5.3", report.reading().model(), "report returns the stamped reading");
        assertEquals(QuotaSampler.route(routeA, "zai"), report.reading().route());

        // routeB has never written its own reading, but shares the exact same key/account: within SPACING it reuses.
        List<QuotaReading> handed = new ArrayList<>();
        QuotaSampler.withLookup(c -> fail("same account was read 5s ago by another route"),
                journal, Clock.fixed(now.plusSeconds(5), ZoneOffset.UTC)).sampleNow(routeB, null, handed::add);
        assertEquals(1, handed.size());
        assertEquals(account, handed.get(0).account());
    }
}
