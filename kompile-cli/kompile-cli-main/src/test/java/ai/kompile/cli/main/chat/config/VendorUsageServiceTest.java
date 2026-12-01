package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow.RequestAuth;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.usage.QuotaReading;
import ai.kompile.cli.main.usage.UsageAccounts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@TemporaryUserHome
class VendorUsageServiceTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-17T00:00:00Z"), ZoneOffset.UTC);
    private static final String SECRET = "never-print-this-credential";
    @TempDir Path home;

    private ChatConfig config(String provider, boolean oauth) {
        ChatConfig config = mock(ChatConfig.class);
        when(config.getProvider()).thenReturn(provider);
        when(config.routeProvider()).thenReturn(ChatConfig.routeProvider(provider, oauth ? "oauth" : null));
        when(config.resolveRequestAuth()).thenReturn(new RequestAuth(SECRET, null,
                Map.of("chatgpt-account-id", "selected-account", "unrelated-header", "do-not-forward"), oauth));
        return config;
    }

    private VendorUsageService service(String body) {
        return new VendorUsageService((uri, headers) -> {
            assertEquals("https", uri.getScheme());
            assertFalse(headers.containsKey("unrelated-header"));
            return new VendorUsageService.Response(200, body);
        }, agent -> RequestAuth.oauth(SECRET, null, Map.of()), CLOCK);
    }

    @Test void codexReportsRealWindowHorizonsAndCreditBalanceWithSelectedAccount() {
        var service = new VendorUsageService((uri, headers) -> {
            assertEquals("https://chatgpt.com/backend-api/wham/usage", uri.toString());
            assertEquals("Bearer " + SECRET, headers.get("Authorization"));
            assertEquals("selected-account", headers.get("ChatGPT-Account-Id"));
            assertFalse(headers.containsKey("unrelated-header"));
            return new VendorUsageService.Response(200, """
                    {"plan_type":"plus", "rate_limit":{
                      "primary_window":{"used_percent":40,"limit_window_seconds":18000,"reset_after_seconds":3600},
                      "secondary_window":{"used_percent":80,"limit_window_seconds":604800,"reset_at":1792886400}},
                     "credits":{"balance":"12.25","unlimited":false}}
                    """);
        }, agent -> fail("Managed OAuth must not read native credentials"), CLOCK);
        var report = service.fetch(config("openai", true));
        assertEquals(VendorUsageService.Status.AVAILABLE, report.status());
        assertTrue(report.text().contains("5-hour window: 40% used, 60% remaining; resets 2026-10-17T01:00:00Z"), report.text());
        assertTrue(report.text().contains("7-day window: 80% used, 20% remaining"), report.text());
        assertTrue(report.text().contains("Extra usage credit balance: 12.25 credits"));
        assertFalse(report.text().contains(SECRET));
    }

    @Test void zeroIsRealButMissingMalformedAndNullWindowsAreNeverZeroOrUnlimited() {
        var report = service("""
                {"rate_limit":{"primary_window":{"used_percent":0,"limit_window_seconds":18000},
                 "secondary_window":null},"credits":{"balance":null}}
                """).fetch(config("openai", true));
        assertTrue(report.text().contains("0% used, 100% remaining (reset not reported)"));
        assertFalse(report.text().contains("7-day"));
        for (String body : new String[]{"{}", "{\"rate_limit\":null}",
                "{\"rate_limit\":{\"primary_window\":{\"used_percent\":\"NaN\"}}}"}) {
            var missing = service(body).fetch(config("openai", true));
            assertEquals(VendorUsageService.Status.UNAVAILABLE, missing.status(), missing.text());
            assertFalse(missing.text().contains("100%"));
        }
    }

    private static final String ORG = "8bc463a6-0000-4000-8000-000000000001";
    private static final String ACCOUNT = "3f2a91c0-0000-4000-8000-000000000002";
    private static final String CLAUDE_USAGE = """
            {"five_hour":{"utilization":25,"resets_at":"2026-10-17T05:00:00Z"},
             "seven_day":{"utilization":90},"seven_day_sonnet":{"utilization":10},
             "seven_day_opus":null,"extra_usage":{"is_enabled":true,"used_credits":125,"monthly_limit":1000}}
            """;

    @Test void claudeReadsSubscriptionViaUsageOnlyNativeAuthAndIncludesAllWindows() {
        ChatConfig config = config("anthropic", false);
        when(config.isClaudeCliNative()).thenReturn(true);
        List<String> asked = new ArrayList<>();
        var service = new VendorUsageService((uri, headers) -> {
            asked.add(uri.toString());
            assertEquals("oauth-2025-04-20", headers.get("anthropic-beta"));
            assertEquals("Bearer " + SECRET, headers.get("Authorization"));
            if (uri.toString().equals("https://api.anthropic.com/api/oauth/profile")) {
                return new VendorUsageService.Response(200, "{\"account\":{\"uuid\":\"" + ACCOUNT
                        + "\",\"email\":\"x@example.test\"},\"organization\":{\"uuid\":\"" + ORG + "\"}}");
            }
            assertEquals("https://api.anthropic.com/api/oauth/usage", uri.toString());
            return new VendorUsageService.Response(200, CLAUDE_USAGE);
        }, agent -> {
            assertEquals("claude", agent);
            return RequestAuth.oauth(SECRET, null, Map.of());
        }, CLOCK);
        var report = service.fetch(config);
        assertTrue(report.text().contains("5-hour window: 25% used, 75% remaining"));
        assertTrue(report.text().contains("7-day window: 90% used, 10% remaining"));
        assertTrue(report.text().contains("7-day Sonnet window: 10% used"));
        assertTrue(report.text().contains("Extra usage spent: 125 credits"));
        assertFalse(report.text().contains("USD"));
        verify(config, never()).resolveRequestAuth();
        // The same windows as numbers, for the account the profile names (never its email).
        QuotaReading reading = report.reading();
        assertNotNull(reading);
        assertEquals(UsageAccounts.claude(ORG, ACCOUNT), reading.account());
        assertEquals("claude", reading.vendor());
        assertEquals(List.of(
                new QuotaReading.Window("5-hour window", 25, Instant.parse("2026-10-17T05:00:00Z")),
                new QuotaReading.Window("7-day window", 90, null),
                new QuotaReading.Window("7-day Sonnet window", 10, null)), reading.windows());
        assertFalse(reading.toString().contains("example.test"));
        assertTrue(asked.contains("https://api.anthropic.com/api/oauth/profile"), asked.toString());
    }

    @Test void aSelectedSetupTokenIsReadForItsOwnQuotaNotTheMachinesLogin() {
        ChatConfig config = config("anthropic", false);
        when(config.isClaudeCliNative()).thenReturn(true);
        var service = new VendorUsageService((uri, headers) -> {
            assertEquals("Bearer setup-token", headers.get("Authorization"));
            // A setup token's scope may not read the profile: the reading is kept, unattributed.
            if (uri.getPath().endsWith("/profile")) return new VendorUsageService.Response(403, "{}");
            return new VendorUsageService.Response(200, CLAUDE_USAGE);
        }, agent -> fail("The machine's own Claude Code login must not stand in for the selected token"),
                CLOCK, c -> "setup-token");
        var report = service.fetch(config);
        assertEquals(VendorUsageService.Status.AVAILABLE, report.status(), report.text());
        assertTrue(report.text().startsWith("Vendor usage — Claude (selected setup token)"), report.text());
        assertNull(report.reading().account());
    }

    @Test void codexAndKeyRoutesNameTheirAccountFromTheCredential() {
        String claims = Base64.getUrlEncoder().withoutPadding().encodeToString(
                "{\"https://api.openai.com/auth\":{\"chatgpt_account_id\":\"ws-1\",\"chatgpt_user_id\":\"user-1\"}}"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String jwt = "e30." + claims + ".sig";
        ChatConfig codex = mock(ChatConfig.class);
        when(codex.getProvider()).thenReturn("openai");
        when(codex.routeProvider()).thenReturn(ChatConfig.routeProvider("openai", "oauth"));
        when(codex.resolveRequestAuth()).thenReturn(RequestAuth.oauth(jwt, null, Map.of("chatgpt-account-id", "ws-1")));
        var reading = service("""
                {"plan_type":"pro","rate_limit":{"primary_window":{"used_percent":40,"limit_window_seconds":18000}}}
                """).fetch(codex).reading();
        assertEquals(UsageAccounts.codex("ws-1", "user-1"), reading.account());
        assertEquals("pro", reading.plan());
        assertEquals(List.of(new QuotaReading.Window("5-hour window", 40, null)), reading.windows());

        // OpenRouter's budget is the key's own: the key is the account, and the used share is its budget's.
        var router = service("{\"data\":{\"limit\":50,\"limit_remaining\":20,\"usage\":30}}")
                .fetch(config("openrouter", false)).reading();
        assertEquals(UsageAccounts.apiKey("openrouter", SECRET), router.account());
        assertTrue(UsageAccounts.isKey(router.account()));
        assertEquals(List.of(new QuotaReading.Window("Key budget", 60, null)), router.windows());
        assertFalse(router.account().contains(SECRET));
        // A balance is not a window: DeepSeek gives no reading.
        assertNull(service("{\"balance_infos\":[{\"currency\":\"USD\",\"total_balance\":\"1\"}]}")
                .fetch(config("deepseek", false)).reading());
    }

    @Test void zaiPreservesFiveHourWeeklyCreditAndMonthlyMcpWindows() {
        var report = service("""
                {"success":true,"code":200,"data":{"limits":[
                  {"type":"TOKENS_LIMIT","unit":3,"number":5,"currentValue":10,"usage":100,"percentage":99,"nextResetTime":1792198800000},
                  {"type":"CREDIT_LIMIT","unit":6,"number":1,"remaining":25,"usage":100,"percentage":75},
                  {"type":"TIME_LIMIT","unit":5,"number":1,"currentValue":2,"usage":10,"percentage":20},
                  {"type":"TOKENS_LIMIT","unit":6,"number":1,"percentage":40},
                  {"type":"FUTURE_LIMIT","percentage":100}],"level":"pro"}}
                """).fetch(config("zai", false));
        assertTrue(report.text().contains("token quota (5 hours): 10% used, 90% remaining"), report.text());
        // Shape from Z.AI's own harness (zai-org/ZCode): unit 6 = week, data.level = the plan tier.
        assertTrue(report.text().contains("token quota (1 week): 40% used"), report.text());
        assertEquals("pro", report.reading().plan());
        assertTrue(report.text().contains("credit quota (1 week): 75% used, 25% remaining"));
        assertTrue(report.text().contains("MCP/search quota (monthly): 2 / 10 used"));
        assertFalse(report.text().contains("100% used"));
        // Every field of the documented shape is read, so nothing is listed as unread.
        assertFalse(report.text().contains("does not read yet"), report.text());
        assertEquals(VendorUsageService.Status.UNAVAILABLE,
                service("{\"success\":true,\"code\":200,\"data\":{\"limits\":[]}}")
                        .fetch(config("zai", false)).status());
        assertEquals(VendorUsageService.Status.ERROR,
                service("{\"success\":false,\"code\":401,\"msg\":\"" + SECRET + "\"}")
                        .fetch(config("zai", false)).status());
    }

    @Test void zaiNamesResponseFieldsItDoesNotReadButNeverTheirValues() {
        var report = service("""
                {"success":true,"code":200,"requestId":"req-value-1","data":{"userId":"acct-value-42",
                  "limits":[{"type":"TOKENS_LIMIT","unit":3,"number":5,"percentage":10,"orgId":"org-value-7"}],
                  "level":"lite"}}
                """).fetch(config("zai", false));
        assertTrue(report.text().contains(
                "Fields Z.AI returned that Kompile does not read yet: data.limits[].orgId, data.userId, requestId"),
                report.text());
        for (String value : List.of("req-value-1", "acct-value-42", "org-value-7")) {
            assertFalse(report.text().contains(value), report.text());
        }
    }

    @Test void openCodeGoReportsItsThreeMetersOnTheKompileManagedKey() {
        var service = new VendorUsageService((uri, headers) -> {
            assertEquals("https://opencode.ai/inference/go/v1/usage", uri.toString());
            assertEquals("Bearer " + SECRET, headers.get("Authorization"));
            // Shape from https://opencode.ai/docs/go/#usage
            return new VendorUsageService.Response(200, """
                    {"usage":{
                      "rolling":{"status":"ok","percent":30,"resetsAt":"2026-11-21T15:00:00.000Z"},
                      "weekly":{"status":"rate-limited","percent":100,"resetsAt":"2026-11-23T00:00:00.000Z"},
                      "monthly":{"status":"ok","percent":50,"resetsAt":"2026-12-01T00:00:00.000Z"}}}
                    """);
        }, agent -> fail("OpenCode Go never reads a native CLI credential"), CLOCK);
        var config = config("opencode", false);
        when(config.getAuthenticationMethod()).thenReturn("api-key");
        when(config.getModel()).thenReturn("opencode-go/glm-5.2");

        var report = service.fetch(config);
        assertEquals(VendorUsageService.Status.AVAILABLE, report.status(), report.text());
        assertTrue(report.text().contains("OpenCode Go 5-hour limit: 30% used, 70% remaining; resets 2026-11-21T15:00:00Z"), report.text());
        assertTrue(report.text().contains("OpenCode Go weekly limit: 100% used, 0% remaining"), report.text());
        assertTrue(report.text().contains("OpenCode Go weekly limit: limit reached"), report.text());
        assertTrue(report.text().contains("OpenCode Go monthly allowance: 50% used"), report.text());
        assertFalse(report.text().contains("does not read yet"), report.text());
        assertFalse(report.text().contains("bills the Console"), report.text());
        assertFalse(report.text().contains(SECRET));
        assertEquals("opencode-go", report.reading().vendor());
        assertEquals(UsageAccounts.apiKey("opencode-go", SECRET), report.reading().account());
        assertEquals(3, report.reading().windows().size());

        // An opencode/ model bills the Console balance: the Go meters are not its allowance.
        when(config.getModel()).thenReturn("opencode/glm-5.2");
        assertTrue(service.fetch(config).text().contains("The selected opencode/glm-5.2 bills the Console credit balance"));
    }

    @Test void openCodeOnItsOwnLoginIsNotQueried() {
        var service = new VendorUsageService((uri, headers) -> fail("no request on OpenCode's own login"),
                agent -> fail("OpenCode's credential store is never read"), CLOCK);
        var config = config("opencode", false);
        when(config.getModel()).thenReturn("opencode-go/glm-5.2");
        var report = service.fetch(config);
        assertEquals(VendorUsageService.Status.UNAVAILABLE, report.status());
        assertTrue(report.text().contains("OpenCode runs on its own login here"), report.text());
        verify(config, never()).resolveRequestAuth();
    }

    @Test void deepseekShowsCurrencyAndBalanceRatherThanSessionSpend() {
        var report = service("""
                {"is_available":true,"balance_infos":[{"currency":"USD","total_balance":"12.50",
                 "granted_balance":"2.00","topped_up_balance":"10.50"}]}
                """).fetch(config("deepseek", false));
        assertTrue(report.text().contains("Available balance: 12.5 USD"));
        assertTrue(report.text().contains("Granted balance: 2 USD"));
    }

    @Test void openrouterBudgetIsNotMislabeledAsAccountCredit() {
        var report = service("""
                {"data":{"limit_remaining":20,"usage":30,"usage_weekly":5,"usage_monthly":10}}
                """).fetch(config("openrouter", false));
        assertTrue(report.text().contains("remaining budget (not account balance): 20 USD"));
        assertTrue(report.text().contains("Account credit balance requires a separate management key"));
    }

    @Test void apiCreditAndUnsupportedRoutesAreHonestAndDoNotMakeGenerationOrUsageRequests() {
        var service = new VendorUsageService((uri, headers) -> fail("Unexpected HTTP request"),
                agent -> fail("Unexpected native credential read"), CLOCK);
        for (String provider : new String[]{"openai", "anthropic", "gemini", "groq", "xai", "github-copilot", "kompile-local", "custom"}) {
            var report = service.fetch(config(provider, false));
            assertEquals(VendorUsageService.Status.UNAVAILABLE, report.status(), report.text());
            assertFalse(report.text().contains("100% remaining"));
        }
        var zai = config("zai", false);
        when(zai.getBaseUrl()).thenReturn(ZaiChatProvider.CREDITS_BASE_URL + "/");
        assertTrue(service.fetch(zai).text().contains("Pay-as-you-go API credits"));
        verify(zai, never()).resolveRequestAuth();
    }

    @Test void proxyCredentialsAreNeverSentToAnOfficialVendorOrRedirect() {
        var service = new VendorUsageService((uri, headers) -> fail("Credential leak"),
                agent -> fail("Credential leak"), CLOCK);
        for (String base : new String[]{"https://proxy.example/v1", "http://api.deepseek.com", "https://api.deepseek.com:8443", "https://user@api.deepseek.com"}) {
            ChatConfig config = config("deepseek", false);
            when(config.getBaseUrl()).thenReturn(base);
            assertEquals(VendorUsageService.Status.UNAVAILABLE, service.fetch(config).status());
            verify(config, never()).resolveRequestAuth();
        }
    }

    @Test void errorsCannotEchoBodiesTokensOrNetworkExceptionsAndDoNotRetry() {
        for (int status : new int[]{302, 401, 403, 429, 500}) {
            AtomicInteger calls = new AtomicInteger();
            var service = new VendorUsageService((uri, headers) -> {
                calls.incrementAndGet();
                return new VendorUsageService.Response(status, "{\"error\":\"" + SECRET + "\"}");
            }, agent -> null, CLOCK);
            var report = service.fetch(config("deepseek", false));
            assertEquals(1, calls.get());
            assertEquals(VendorUsageService.Status.ERROR, report.status());
            assertTrue(report.text().contains("HTTP " + status));
            assertFalse(report.text().contains(SECRET));
        }
        var service = new VendorUsageService((uri, headers) -> { throw new java.io.IOException(SECRET); }, agent -> null, CLOCK);
        assertFalse(service.fetch(config("deepseek", false)).text().contains(SECRET));
        for (String body : new String[]{"null", "[]", "not json", "x".repeat(1024 * 1024 + 1)}) {
            assertEquals(VendorUsageService.Status.ERROR, service(body).fetch(config("deepseek", false)).status());
        }
    }

    @Test void realHttpTransportDoesNotFollowRedirectsOrForwardTheCredential() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger leaked = new AtomicInteger();
        server.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().set("Location", "/must-not-follow");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/must-not-follow", exchange -> {
            leaked.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            var response = VendorUsageService.get(java.net.URI.create("http://127.0.0.1:"
                    + server.getAddress().getPort() + "/redirect"), Map.of("Authorization", "Bearer " + SECRET));
            assertEquals(302, response.status());
            assertEquals(0, leaked.get());
        } finally { server.stop(0); }
    }

    @Test void realHttpTransportBoundsTheBodyWhileReadingIt() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/large", exchange -> {
            byte[] body = new byte[1024 * 1024 + 1];
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
            catch (java.io.IOException clientCancelled) { /* The size guard can stop the upload early. */ }
        });
        server.createContext("/small", exchange -> {
            byte[] body = "{\"data\":{}}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            assertEquals("{\"data\":{}}", VendorUsageService.get(java.net.URI.create(base + "/small"), Map.of()).body());
            assertThrows(java.io.IOException.class, () -> VendorUsageService.get(java.net.URI.create(base + "/large"), Map.of()));
        } finally { server.stop(0); }
    }

    @Test void cancellationPreservesInterrupt() {
        var service = new VendorUsageService((uri, headers) -> { throw new InterruptedException(); }, agent -> null, CLOCK);
        try {
            assertEquals(VendorUsageService.Status.ERROR, service.fetch(config("deepseek", false)).status());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally { Thread.interrupted(); }
    }

    @Test void nativeFileReadsDoNotImportOrModifyCredentialsAndRespectHomeOverrides() throws Exception {
        Path claude = Files.createDirectories(home.resolve("claude-custom")).resolve(".credentials.json");
        String json = "{\"claudeAiOauth\":{\"accessToken\":\"" + SECRET + "\",\"expiresAt\":4102444800000}}";
        Files.writeString(claude, json);
        RequestAuth auth = VendorUsageService.readNativeAuth("claude", home,
                name -> "CLAUDE_CONFIG_DIR".equals(name) ? claude.getParent().toString() : null);
        assertEquals(SECRET, auth.token());
        assertEquals(json, Files.readString(claude));
        assertFalse(Files.exists(home.resolve(".kompile/auth.json")));
        Path codex = Files.createDirectories(home.resolve(".codex")).resolve("auth.json");
        Files.writeString(codex, "{\"tokens\":{\"access_token\":\"" + SECRET + "\",\"account_id\":\"native-account\"}}");
        auth = VendorUsageService.readNativeAuth("codex", home, name -> null);
        assertEquals("native-account", auth.headers().get("ChatGPT-Account-Id"));
        assertFalse(auth.toString().contains(SECRET));
    }

    @Test void missingFiguresAndTinyCreditBalancesAreNotRoundedIntoFakeAllowance() {
        assertEquals(VendorUsageService.Status.UNAVAILABLE,
                service("{\"plan_type\":\"plus\"}").fetch(config("openai", true)).status());
        assertEquals(VendorUsageService.Status.UNAVAILABLE,
                service("{\"data\":{}}").fetch(config("openrouter", false)).status());
        assertTrue(service("{\"balance_infos\":[{\"currency\":\"USD\",\"total_balance\":\"0.000001\"}]}")
                .fetch(config("deepseek", false)).text().contains("0.000001 USD"));
    }

    @Test void selectedPassthroughAgentWinsOverStaleDirectProviderSettings() {
        ChatConfig config = config("anthropic", false);
        when(config.isClaudeCliNative()).thenReturn(true);
        when(config.getChatMode()).thenReturn("passthrough");
        when(config.getPassthroughAgent()).thenReturn("codex");
        var service = new VendorUsageService((uri, headers) -> {
            assertEquals("chatgpt.com", uri.getHost());
            return new VendorUsageService.Response(200, "{\"credits\":{\"balance\":1}}");
        }, agent -> {
            assertEquals("codex", agent);
            return RequestAuth.oauth(SECRET, null, Map.of("ChatGPT-Account-Id", "native-account"));
        }, CLOCK);
        assertTrue(service.fetch(config).text().contains("OpenAI Codex"));
        verify(config, never()).resolveRequestAuth();
    }

    @Test void nativeMissingAndExpiredCredentialsNeverFallBackToAnotherApiAccount() throws Exception {
        assertNull(VendorUsageService.readNativeAuth("claude", home, name -> null));
        Path file = Files.createDirectories(home.resolve(".claude")).resolve(".credentials.json");
        Files.writeString(file, "{\"claudeAiOauth\":{\"accessToken\":\"" + SECRET + "\",\"expiresAt\":1}}");
        assertThrows(java.io.IOException.class, () -> VendorUsageService.readNativeAuth("claude", home, name -> null));
        ChatConfig config = config("anthropic", false);
        when(config.isClaudeCliNative()).thenReturn(true);
        var service = new VendorUsageService((uri, headers) -> fail("No HTTP without native login"), agent -> null, CLOCK);
        assertEquals(VendorUsageService.Status.UNAVAILABLE, service.fetch(config).status());
        verify(config, never()).resolveRequestAuth();
    }

    private static final String DEEPSEEK_BALANCE = "{\"balance_infos\":[{\"currency\":\"USD\",\"total_balance\":\"1\"}]}";

    private VendorUsageService sharing(VendorUsageService.Transport transport, Path backoff, Instant now) {
        return new VendorUsageService(transport, agent -> null, Clock.fixed(now, ZoneOffset.UTC), c -> null,
                () -> backoff, new HashMap<>());
    }

    @Test void aRateLimitBacksOffEveryProcessUntilRetryAfterAndASuccessClearsIt() throws Exception {
        Path backoff = home.resolve("usage-backoff.json");
        AtomicInteger calls = new AtomicInteger();
        int[] status = {429};
        VendorUsageService.Transport transport = (uri, headers) -> {
            calls.incrementAndGet();
            return status[0] == 429 ? new VendorUsageService.Response(429, "{}", Duration.ofSeconds(120))
                    : new VendorUsageService.Response(200, DEEPSEEK_BALANCE);
        };
        Instant start = CLOCK.instant();
        var limited = sharing(transport, backoff, start).fetch(config("deepseek", false));
        assertEquals(VendorUsageService.Status.ERROR, limited.status());
        assertEquals(start.plusSeconds(120), limited.retryAt());
        assertTrue(limited.text().contains("HTTP 429") && limited.text().contains("Retry-After 120s"), limited.text());
        assertFalse(Files.readString(backoff).contains(SECRET), "the backoff file keys a hash, never the credential");

        // Another process sharing the file sends nothing while the backoff lasts, even though the vendor would answer.
        status[0] = 200;
        var held = sharing(transport, backoff, start.plusSeconds(60)).fetch(config("deepseek", false));
        assertEquals(1, calls.get());
        assertEquals(VendorUsageService.Status.ERROR, held.status());
        assertEquals(limited.retryAt(), held.retryAt());
        assertTrue(held.text().contains("not querying it again before " + limited.retryAt()), held.text());

        // Past Retry-After the lookup goes out; its success clears the entry for everyone.
        var after = sharing(transport, backoff, start.plusSeconds(121)).fetch(config("deepseek", false));
        assertEquals(VendorUsageService.Status.AVAILABLE, after.status(), after.text());
        assertEquals(2, calls.get());
        assertEquals("{}", Files.readString(backoff).strip());
    }

    @Test void theClaudeProfileIsReadOncePerToken() {
        ChatConfig config = config("anthropic", false);
        when(config.isClaudeCliNative()).thenReturn(true);
        AtomicInteger profiles = new AtomicInteger();
        var service = new VendorUsageService((uri, headers) -> {
            if (uri.getPath().endsWith("/profile")) {
                profiles.incrementAndGet();
                return new VendorUsageService.Response(200, "{\"account\":{\"uuid\":\"" + ACCOUNT
                        + "\"},\"organization\":{\"uuid\":\"" + ORG + "\"}}");
            }
            return new VendorUsageService.Response(200, CLAUDE_USAGE);
        }, agent -> RequestAuth.oauth(SECRET, null, Map.of()), CLOCK, c -> null, () -> null, new HashMap<>());
        assertEquals(UsageAccounts.claude(ORG, ACCOUNT), service.fetch(config).reading().account());
        assertEquals(UsageAccounts.claude(ORG, ACCOUNT), service.fetch(config).reading().account());
        assertEquals(1, profiles.get(), "a token belongs to one account for life");
    }

    @Test void aRateLimitedProfileIsNotRememberedAsUnreadable() {
        ChatConfig config = config("anthropic", false);
        when(config.isClaudeCliNative()).thenReturn(true);
        AtomicInteger profiles = new AtomicInteger();
        var service = new VendorUsageService((uri, headers) -> {
            if (uri.getPath().endsWith("/profile")) {
                return profiles.incrementAndGet() == 1 ? new VendorUsageService.Response(429, "{}")
                        : new VendorUsageService.Response(200, "{\"account\":{\"uuid\":\"" + ACCOUNT
                        + "\"},\"organization\":{\"uuid\":\"" + ORG + "\"}}");
            }
            return new VendorUsageService.Response(200, CLAUDE_USAGE);
        }, agent -> RequestAuth.oauth(SECRET, null, Map.of()), CLOCK, c -> null, () -> null, new HashMap<>());
        assertNull(service.fetch(config).reading().account());
        assertEquals(UsageAccounts.claude(ORG, ACCOUNT), service.fetch(config).reading().account());
    }

    @Test void retryAfterAcceptsDelaySecondsAndHttpDates() {
        Instant now = Instant.parse("2026-10-17T00:00:00Z");
        assertEquals(Duration.ofSeconds(120), VendorUsageService.retryAfter(" 120 ", now));
        assertEquals(Duration.ofMinutes(5), VendorUsageService.retryAfter("Sat, 17 Oct 2026 00:05:00 GMT", now));
        for (String value : new String[]{null, "", "0", "-5", "soon", "Fri, 16 Oct 2026 23:00:00 GMT"}) {
            assertNull(VendorUsageService.retryAfter(value, now), String.valueOf(value));
        }
    }

    /** agy 1.5.18's answer to {@code agy -p /usage --output-format json}, captured live (2026-11-27). */
    private static final String AGY_USAGE = """
            {"conversation_id":"","status":"SUCCESS","response":"Gemini Models\\tWeekly Limit Remaining\\t79%\\t2026-12-04T00:22:43Z\\n",
             "duration_seconds":0,"num_turns":0,"usage":{"input_tokens":0,"output_tokens":0,"total_tokens":0},
             "command":{"name":"usage","data":{"description":"Within each group, models share a weekly limit and a 5-hour limit.",
              "groups":[
               {"name":"Gemini Models","description":"Models within this group: Gemini 4 Neon, Gemini 3.8 Flash",
                "buckets":[
                 {"id":"gemini-weekly","name":"Weekly Limit Remaining","window":"weekly","remaining_fraction":0.7918722629547119,"reset_time":"2026-12-04T00:22:43Z"},
                 {"id":"gemini-5h","name":"Five Hour Limit Remaining","window":"5h","remaining_fraction":0.18893566727638245,"reset_time":"2026-11-27T05:22:43Z"}]},
               {"name":"Claude and GPT models","description":"Models within this group: Claude Opus 5.5, GPT-OSS 120B",
                "buckets":[
                 {"id":"3p-weekly","name":"Weekly Limit Remaining","window":"weekly","remaining_fraction":1,"reset_time":"1970-01-01T00:00:00Z"},
                 {"id":"3p-5h","name":"Five Hour Limit Remaining","window":"5h","remaining_fraction":1,"reset_time":"1970-01-01T00:00:00Z"}]}]}}}
            """;

    private VendorUsageService agyService(VendorUsageService.AgyUsage agy) {
        return new VendorUsageService((uri, headers) -> fail("agy reports its own quota; no HTTP"),
                agent -> fail("agy's sign-in is never read"), CLOCK, c -> null, () -> null, new HashMap<>(), agy);
    }

    private ChatConfig agyRoute() {
        ChatConfig config = config("gemini", true);
        when(config.isAgyCliNative()).thenReturn(true);
        return config;
    }

    @Test void theAgyRouteShowsEveryQuotaWindowAgyReportsAndJournalsThem() {
        List<Boolean> ownLogin = new ArrayList<>();
        var report = agyService(own -> {
            ownLogin.add(own);
            return new VendorUsageService.AgyUsageResult(0, AGY_USAGE);
        }).fetch(agyRoute());

        assertEquals(VendorUsageService.Status.AVAILABLE, report.status(), report.text());
        assertEquals(List.of(true), ownLogin, "the chat's agy route runs on agy's own sign-in, never an inherited key");
        assertTrue(report.text().startsWith("Vendor usage — Antigravity (agy)\n"), report.text());
        assertTrue(report.text().contains("Gemini Models weekly window: 20.81% used, 79.19% remaining; resets 2026-12-04T00:22:43Z"), report.text());
        assertTrue(report.text().contains("Gemini Models 5-hour window: 81.11% used, 18.89% remaining; resets 2026-11-27T05:22:43Z"), report.text());
        assertTrue(report.text().contains("Claude and GPT models 5-hour window: 0% used, 100% remaining (reset not reported)"),
                "an untouched window's epoch reset is not a reset time: " + report.text());

        QuotaReading reading = report.reading();
        assertNotNull(reading);
        assertEquals(UsageAccounts.GEMINI, reading.vendor());
        assertEquals(4, reading.windows().size());
        assertEquals(Instant.parse("2026-11-27T05:22:43Z"), reading.windows().get(1).resetsAt());
        assertNull(reading.windows().get(3).resetsAt());
    }

    @Test void aStoredGeminiApiKeyHasNoAccountQuotaSoAgyIsNotAsked() {
        ChatConfig config = agyRoute();
        when(config.effectiveCredentialName()).thenReturn("studio");
        var report = agyService(own -> fail("agy must not be launched for a key route")).fetch(config);

        assertEquals(VendorUsageService.Status.UNAVAILABLE, report.status());
        assertTrue(report.text().contains("'studio'") && report.text().contains("aistudio.google.com/usage"), report.text());
        assertNull(report.reading());
    }

    @Test void agyPassthroughReadsAgyAsItRunsAndFailuresInferNoAllowance() {
        ChatConfig passthrough = config("anthropic", false);
        when(passthrough.getChatMode()).thenReturn("passthrough");
        when(passthrough.getPassthroughAgent()).thenReturn("agy");
        List<Boolean> ownLogin = new ArrayList<>();
        var report = agyService(own -> {
            ownLogin.add(own);
            return new VendorUsageService.AgyUsageResult(0, AGY_USAGE);
        }).fetch(passthrough);
        assertEquals(VendorUsageService.Status.AVAILABLE, report.status(), report.text());
        assertEquals(List.of(false), ownLogin, "passthrough agy keeps the environment it runs with");

        var notInstalled = agyService(own -> null).fetch(agyRoute());
        assertEquals(VendorUsageService.Status.UNAVAILABLE, notInstalled.status());
        assertTrue(notInstalled.text().contains("not installed"), notInstalled.text());

        var apiKey = agyService(own -> new VendorUsageService.AgyUsageResult(
                VendorUsageService.AGY_NO_ACCOUNT_QUOTA_EXIT, "")).fetch(agyRoute());
        assertEquals(VendorUsageService.Status.UNAVAILABLE, apiKey.status());
        assertTrue(apiKey.text().contains("GEMINI_API_KEY"), apiKey.text());

        for (var broken : List.of(new VendorUsageService.AgyUsageResult(1, SECRET),
                new VendorUsageService.AgyUsageResult(0, "{\"status\":\"ERROR\",\"error\":\"" + SECRET + "\"}"),
                new VendorUsageService.AgyUsageResult(0, "not json " + SECRET))) {
            var failed = agyService(own -> broken).fetch(agyRoute());
            assertEquals(VendorUsageService.Status.ERROR, failed.status(), failed.text());
            assertFalse(failed.text().contains(SECRET), "agy's output is never echoed: " + failed.text());
            assertFalse(failed.text().contains("% remaining"));
        }
    }

    @Test void agyNonInteractiveEnvironmentStripsGuiVarsAndPreservesKeyringDbus() {
        Map<String, String> env = new HashMap<>();
        env.put("DISPLAY", ":0");
        env.put("WAYLAND_DISPLAY", "wayland-0");
        env.put("BROWSER", "google-chrome");
        env.put("DBUS_SESSION_BUS_ADDRESS", "unix:path=/run/user/1000/bus");
        env.put("XDG_RUNTIME_DIR", "/run/user/1000");
        env.put("GEMINI_API_KEY", "secret-key");

        VendorUsageService.applyNonInteractiveAgyEnvironment(env, true);
        assertFalse(env.containsKey("DISPLAY"));
        assertFalse(env.containsKey("WAYLAND_DISPLAY"));
        assertFalse(env.containsKey("BROWSER"));
        assertFalse(env.containsKey("GEMINI_API_KEY"));
        assertEquals("true", env.get("CI"));
        assertEquals("unix:path=/run/user/1000/bus", env.get("DBUS_SESSION_BUS_ADDRESS"),
                "D-Bus session bus must stay intact for silent OS keyring lookup");
        assertEquals("/run/user/1000", env.get("XDG_RUNTIME_DIR"));

        assertTrue(VendorUsageService.isAgyAuthPromptLine("Authentication required. Please visit the URL to log in:"));
        assertTrue(VendorUsageService.isAgyAuthPromptLine("Waiting for authentication (timeout 60s)..."));
        assertTrue(VendorUsageService.isAgyAuthPromptLine("Or, paste the authorization code here and press Enter:"));
        assertTrue(VendorUsageService.isAgyAuthPromptLine("  https://accounts.google.com/o/oauth2/auth?client_id=x"));
        assertFalse(VendorUsageService.isAgyAuthPromptLine("{\"status\":\"SUCCESS\"}"));
    }

    @Test void agyAuthRequiredBacksOffBackgroundProbesAndExplicitUsageClearsBackoffOnSuccess() throws Exception {
        Path backoffFile = Files.createTempDirectory("agy-backoff").resolve("usage-backoff.json");
        int[] calls = {0};
        boolean[] signedIn = {false};
        VendorUsageService service = new VendorUsageService(
                (uri, headers) -> fail("agy reports its own quota; no HTTP"),
                agent -> fail("agy's sign-in is never read"),
                CLOCK, c -> null, () -> backoffFile, new HashMap<>(),
                own -> {
                    calls[0]++;
                    return signedIn[0]
                            ? new VendorUsageService.AgyUsageResult(0, AGY_USAGE)
                            : new VendorUsageService.AgyUsageResult(1, "", true);
                });

        ChatConfig route = agyRoute();
        var first = service.fetch(route);
        assertEquals(VendorUsageService.Status.ERROR, first.status(), first.text());
        assertNotNull(first.retryAt(), "authRequired triggers shared backoff");
        assertTrue(first.text().contains("no browser was opened"), first.text());
        assertEquals(1, calls[0]);

        // Second background probe during backoff does not spawn agy again.
        var backedOff = service.fetch(route);
        assertEquals(VendorUsageService.Status.ERROR, backedOff.status(), backedOff.text());
        assertEquals(first.retryAt(), backedOff.retryAt());
        assertEquals(1, calls[0], "background probe must stay backed off");

        // User signs in and runs explicit /usage: allowed to probe once, succeeds, and clears backoff.
        signedIn[0] = true;
        var explicit = service.fetchExplicit(route);
        assertEquals(VendorUsageService.Status.AVAILABLE, explicit.status(), explicit.text());
        assertNotNull(explicit.reading());
        assertEquals(2, calls[0]);

        // Subsequent background probe is no longer backed off.
        var resumed = service.fetch(route);
        assertEquals(VendorUsageService.Status.AVAILABLE, resumed.status(), resumed.text());
        assertEquals(3, calls[0]);
    }
}
