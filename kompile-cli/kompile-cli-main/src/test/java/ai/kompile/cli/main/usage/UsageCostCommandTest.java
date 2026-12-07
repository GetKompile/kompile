package ai.kompile.cli.main.usage;

import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.TokenUsageJournal.Detail;
import ai.kompile.cli.main.chat.TokenUsageJournal.Entry;
import ai.kompile.cli.main.chat.TokenUsageJournal.Scan;
import ai.kompile.cli.main.chat.config.ModelPriceCatalog;
import ai.kompile.cli.main.usage.UsageCostCommand.GroupBy;
import ai.kompile.cli.main.usage.UsageCostCommand.Query;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class UsageCostCommandTest {
    @TempDir Path temp;

    private static final Instant T0 = Instant.parse("2026-11-20T10:00:00Z");
    private static final String PROJECT = "/work/project";

    /** A user table with one rate card for provider {@code test}: input 1, cache write 5m 2, cache read 0.5, output 4 (per M). */
    private ModelPriceCatalog catalog() throws Exception {
        Path prices = temp.resolve("model-prices.json");
        Files.writeString(prices, """
                {"schemaVersion": 1, "version": "test-2026", "rules": [
                  {"provider": "test", "model": "fixture-*", "input": 1, "cacheWrite5m": 2,
                   "cacheWrite1h": 3, "cacheRead": 0.5, "output": 4}
                ]}
                """);
        return ModelPriceCatalog.withOverride(prices);
    }

    /**
     * chat-A: a first request that writes 4,000 cache tokens, then a cached follow-up; sub-1, a subagent
     * of chat-A; chat-B on a model no rule prices. Priced by hand: 0.0098 + 0.0018 + 0.0009 = $0.0125.
     */
    private List<Entry> fixture(ModelPriceCatalog catalog) {
        List<Entry> raw = List.of(
                new Entry(T0, "chat-A", PROJECT, "coder", "test", "fixture-m", 1000, 200, 0, 4000,
                        null, 0, Detail.of(0, 0, Detail.SOURCE_KOMPILE)),
                new Entry(T0.plusSeconds(60), "chat-A", PROJECT, "coder", "test", "fixture-m", 100, 50, 3000, 0,
                        null, 0, Detail.of(0, 0, Detail.SOURCE_KOMPILE)),
                new Entry(T0.plusSeconds(120), "sub-1", PROJECT, "explore", "test", "fixture-m", 500, 100, 0, 0,
                        "chat-A", 0, Detail.of(0, 0, Detail.SOURCE_KOMPILE)),
                new Entry(T0.plusSeconds(180), "chat-B", PROJECT, "coder", "test", "unknown-model", 10, 10, 0, 0,
                        null, 0, null));
        return raw.stream().map(entry -> TokenUsageJournal.priced(entry, catalog)).toList();
    }

    private static Query query(GroupBy by) {
        return new Query(T0.minusSeconds(3_600), T0.plusSeconds(3_600), PROJECT, null, by);
    }

    @Test
    void componentsAreLabelledAndUnpricedRequestsAreCountedApartNeverAsZeroDollars() throws Exception {
        UsageCostSummary all = UsageCostSummary.of(fixture(catalog()));
        assertEquals(4, all.requests());
        assertEquals(3, all.priced());
        assertEquals(1, all.unpriced());
        assertEquals(0.0125, all.totalUsd(), 1e-9);
        assertEquals(0.0016, all.uncachedInputUsd(), 1e-9, "uncached input");
        assertEquals(0.0080, all.newContextWrittenUsd(), 1e-9, "new context written (cache writes)");
        assertEquals(0.0015, all.carriedContextReReadUsd(), 1e-9, "carried context re-read (cache reads)");
        assertEquals(0.0014, all.outputUsd(), 1e-9, "output");
        assertTrue(all.componentsLine().contains("carried context re-read $0.0015"), all.componentsLine());
        assertTrue(all.componentsLine().contains("new context written $0.0080"), all.componentsLine());
    }

    private static Entry onAccount(Entry entry, String account) {
        return entry.withDetail(entry.detail().withAccount(account));
    }

    @Test
    void onlyRequestsChargedPerTokenCostDollarsAndPlanOrUnknownAccountsAreCountedApart() throws Exception {
        List<Entry> priced = fixture(catalog());
        List<Entry> entries = List.of(
                onAccount(priced.get(0), "claude:login-1"),   // chat-A on a subscription login
                onAccount(priced.get(1), "claude:login-1"),
                onAccount(priced.get(2), "test:key-9f"),      // its subagent on an API key: $0.0009
                priced.get(3));                                // chat-B: no account recorded
        Function<Entry, UsageCostSummary.Billing> billing = entry -> UsageCostSummary.billing(entry, Set.of());

        UsageCostSummary all = UsageCostSummary.of(entries, billing);
        assertEquals(1, all.priced());
        assertEquals(2, all.onPlan());
        assertEquals(1, all.accountUnknown());
        assertEquals(0, all.unpriced(), "plan and unknown requests are not 'unpriced'");
        assertEquals(0.0009, all.totalUsd(), 1e-9, "only the API-key request costs dollars");
        assertEquals(UsageCostSummary.Billing.PLAN, UsageCostSummary.billing(entries.get(2), Set.of("test:key-9f")),
                "a key with a quota window (a coding-plan key) is a plan");

        String text = UsageCostCommand.render(query(GroupBy.session), new Scan(entries, 2, 0, 0), billing,
                ZoneOffset.UTC, false);
        assertTrue(text.contains("Requests   4  (1 priced · 0 unpriced · 2 on a plan · 1 account unknown)"), text);
        assertTrue(text.contains("excludes 2 plan requests, which spend quota, not dollars"), text);
        assertTrue(text.contains("1 request whose account is unknown, so not priced"), text);
        String chatA = text.lines().filter(line -> line.startsWith("  chat-A")).findFirst().orElseThrow();
        assertTrue(chatA.strip().endsWith("plan"), chatA);
        String chatB = text.lines().filter(line -> line.startsWith("  chat-B")).findFirst().orElseThrow();
        assertTrue(chatB.strip().endsWith("no account"), chatB);

        String planOnly = UsageCostCommand.render(query(GroupBy.session), new Scan(entries.subList(0, 2), 1, 0, 0),
                billing, ZoneOffset.UTC, false);
        assertTrue(planOnly.contains("Quota      not measured yet: 2 plan requests, no quota fit for the account"), planOnly);
        assertFalse(planOnly.contains("charged per token"), planOnly);
        assertFalse(planOnly.contains("$"), "a range spent only on a plan shows no dollar figure: " + planOnly);

        JsonNode json = new ObjectMapper().readTree(UsageCostCommand.render(query(GroupBy.session),
                new Scan(entries, 2, 0, 0), billing, ZoneOffset.UTC, true));
        assertEquals(2, json.path("totals").path("onPlan").asInt());
        assertEquals(1, json.path("totals").path("accountUnknown").asInt());
        assertEquals(0.0009, json.path("totals").path("costUsd").asDouble(), 1e-9);
    }

    @Test
    void planRowsShowTheirQuotaShareAndApiKeyRowsDollarsWithNoDollarWordingForAPlanOnlyRange() throws Exception {
        List<Entry> priced = fixture(catalog());
        String login = "claude:login-1";
        List<Entry> plan = List.of(onAccount(priced.get(0), login), onAccount(priced.get(1), login));
        Function<Entry, UsageCostSummary.Billing> billing = entry -> UsageCostSummary.billing(entry, Set.of(login));
        // 100% of the window per API-priced dollar: chat-A's $0.0098 + $0.0018 is 1.16%, its first request 0.98%.
        QuotaRates.Fit fit = new QuotaRates.Fit(login, "claude", "max", "7-day window", 10, 10, 1.0,
                Map.of("fixture-m", new QuotaRates.Rate("fixture-m", true, 100, 1, 1, 10, null, Double.NaN, true)), 0,
                QuotaRates.Weighting.PRICE_RATIOS_ASSUMED);
        UsageCostCommand.TableQuota quota = UsageCostCommand.TableQuota.of(List.of(fit));

        String text = UsageCostCommand.render(query(GroupBy.session), new Scan(plan, 1, 0, 0), billing, quota,
                ZoneOffset.UTC, false);
        assertTrue(text.startsWith("Model usage · "), text);
        assertTrue(text.contains("Requests   2  (2 on a plan)\n"), text);
        assertTrue(text.contains("Quota      1.16% of " + UsageAccounts.label(login) + "'s 7-day window\n"), text);
        String header = text.lines().filter(line -> line.contains("REQ")).findFirst().orElseThrow();
        assertTrue(header.strip().endsWith("QUOTA"), header);
        assertFalse(header.contains("UNPRICED"), header);
        String chatA = text.lines().filter(line -> line.startsWith("  chat-A")).findFirst().orElseThrow();
        assertTrue(chatA.strip().endsWith("1.16%"), chatA);
        assertTrue(text.contains(" · 0.98% quota\n"), "startup overhead is quota too: " + text);
        assertTrue(text.contains("Quota is each row's estimated share"), text);
        for (String dollarWording : List.of("$", "Dollars come", "Prices ", "charged per token", "Cost ")) {
            assertFalse(text.contains(dollarWording), dollarWording + " in a plan-only report: " + text);
        }

        // A subagent on an API key beside the plan chat: that row in dollars, the chat's in quota.
        List<Entry> mixed = List.of(plan.get(0), plan.get(1), onAccount(priced.get(2), "test:key-9f"));
        String both = UsageCostCommand.render(query(GroupBy.session), new Scan(mixed, 2, 0, 0), billing, quota,
                ZoneOffset.UTC, false);
        assertTrue(both.startsWith("Model usage and cost · "), both);
        String bothHeader = both.lines().filter(line -> line.contains("REQ")).findFirst().orElseThrow();
        assertTrue(bothHeader.strip().endsWith("$ / QUOTA"), bothHeader);
        String own = both.lines().filter(line -> line.startsWith("  chat-A")).findFirst().orElseThrow();
        assertTrue(own.strip().endsWith("1.16%"), own);
        String sub = both.lines().filter(line -> line.contains("subagents (1 run)")).findFirst().orElseThrow();
        assertTrue(sub.strip().endsWith("$0.0009"), sub);
        String total = both.lines().filter(line -> line.startsWith("  TOTAL")).findFirst().orElseThrow();
        assertTrue(total.strip().endsWith("$0.0009 + 1.16%"), total);
    }

    @Test
    void aSessionReportWithNoWindowCoversTheWholeSessionFromItsFirstRequest() throws Exception {
        Path conversations = temp.resolve("whole-session");
        Instant now = Instant.now();
        Instant first = now.minus(Duration.ofDays(3));
        for (Instant at : List.of(first, now.minus(Duration.ofHours(1)))) {
            TokenUsageJournal.append(TokenUsageJournal.pathFor(conversations, "chat-W"),
                    new Entry(at, "chat-W", PROJECT, "coder", "test", "fixture-m", 100, 10, 0, 0, null, 0,
                            Detail.of(0, 0, Detail.SOURCE_KOMPILE)));
        }
        Path noReadings = temp.resolve("no-readings.jsonl");

        UsageCostCommand whole = new UsageCostCommand();
        new CommandLine(whole).parseArgs("--session", "chat-W", "--project", PROJECT);
        String text = whole.report(conversations, noReadings);
        assertTrue(text.contains("Requests   2"), text);
        String from = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)
                .format(first.truncatedTo(ChronoUnit.MINUTES).atZone(ZoneId.systemDefault()));
        assertTrue(text.contains(" · " + from + " → "), "the range starts at the session's first request: " + text);

        UsageCostCommand day = new UsageCostCommand();
        new CommandLine(day).parseArgs("--session", "chat-W", "--project", PROJECT, "--since", "24h");
        assertTrue(day.report(conversations, noReadings).contains("Requests   1"), "an explicit window still narrows it");

        UsageCostCommand everyone = new UsageCostCommand();
        new CommandLine(everyone).parseArgs("--project", PROJECT);
        assertTrue(everyone.report(conversations, noReadings).contains("Requests   1"), "no session: the last 24h");
    }

    @Test
    void startupOverheadIsEachSessionsFirstRequestAndUnpricedFirstRequestsStayApart() throws Exception {
        UsageCostSummary.Startup startup = UsageCostSummary.Startup.of(fixture(catalog()));
        assertEquals(3, startup.sessions(), "chat-A, its subagent sub-1, and chat-B");
        assertEquals(2, startup.priced());
        assertEquals(1, startup.unpriced());
        assertEquals(5_820, startup.tokens(), "5,200 (chat-A first) + 600 (sub-1 first) + 20 (chat-B first)");
        assertEquals(0.0107, startup.totalUsd(), 1e-9);
        assertEquals(0.00535, startup.meanUsd(), 1e-9, "mean over priced sessions only");
    }

    @Test
    void sessionGroupingRollsSubagentsUnderTheirChatAndNamesUnpricedRequests() throws Exception {
        String text = UsageCostCommand.render(query(GroupBy.session),
                new Scan(fixture(catalog()), 2, 0, 0), ZoneOffset.UTC, false);
        assertTrue(text.contains("Requests   4  (3 priced · 1 unpriced)"), text);
        assertTrue(text.contains("Cost by component (priced requests)"), text);
        assertTrue(text.contains("carried context re-read"), text);
        assertTrue(text.contains("Startup overhead"), text);
        assertTrue(text.contains("└ subagents (1 run)"), text);
        String chatB = text.lines().filter(line -> line.startsWith("  chat-B")).findFirst().orElseThrow();
        assertTrue(chatB.contains("unpriced"), chatB);
    }

    @Test
    void jsonCarriesTheSameTotalsAndANullCostForAnUnpricedRow() throws Exception {
        String json = UsageCostCommand.render(query(GroupBy.session),
                new Scan(fixture(catalog()), 2, 0, 0), ZoneOffset.UTC, true);
        JsonNode root = new ObjectMapper().readTree(json);
        assertEquals(4, root.path("totals").path("requests").asInt());
        assertEquals(3, root.path("totals").path("priced").asInt());
        assertEquals(0.0125, root.path("totals").path("costUsd").asDouble(), 1e-9);
        assertEquals(3, root.path("startup").path("sessions").asInt());
        assertEquals(0.0107, root.path("startup").path("totalUsd").asDouble(), 1e-9);
        assertEquals("test-2026", root.path("prices").get(0).asText());
        JsonNode chatB = null;
        for (JsonNode row : root.path("rows")) {
            if ("chat-B".equals(row.path("key").asText())) chatB = row;
        }
        assertNotNull(chatB);
        assertTrue(chatB.path("totals").path("costUsd").isNull(), "an unpriced row has no dollar figure, not 0");
        JsonNode chatA = null;
        for (JsonNode row : root.path("rows")) {
            if ("chat-A".equals(row.path("key").asText())) chatA = row;
        }
        assertNotNull(chatA);
        assertEquals(1, chatA.path("subagents").path("runs").asInt());
    }

    @Test
    void groupingByModelSumsEveryRequestIncludingSubagentsAndNamesTheUnpricedModel() throws Exception {
        String text = UsageCostCommand.render(query(GroupBy.model),
                new Scan(fixture(catalog()), 2, 0, 0), ZoneOffset.UTC, false);
        assertTrue(text.contains("By model"), text);
        String unknown = text.lines().filter(line -> line.startsWith("  unknown-model")).findFirst().orElseThrow();
        assertTrue(unknown.contains("unpriced"), unknown);
    }

    @Test
    void groupingByVendorAndByAccountSplitsTheSameRequestsByWhoWasCharged() throws Exception {
        String key = UsageAccounts.apiKey("openrouter", "sk-or-test");
        List<Entry> entries = new ArrayList<>(fixture(catalog()));
        entries.add(TokenUsageJournal.priced(new Entry(T0.plusSeconds(240), "chat-C", PROJECT, "coder", "openrouter",
                "vendor/model-x", 100, 10, 0, 0, null, 0,
                new Detail(0, 0, Detail.SOURCE_KOMPILE, null, null, null, null, 0.5, null).withAccount(key)), catalog()));

        String byVendor = UsageCostCommand.render(query(GroupBy.vendor), new Scan(entries, 3, 0, 0), ZoneOffset.UTC, false);
        assertTrue(byVendor.contains("By vendor"), byVendor);
        String openrouter = byVendor.lines().filter(line -> line.startsWith("  openrouter")).findFirst().orElseThrow();
        assertTrue(openrouter.contains("$0.50"), openrouter);
        assertTrue(byVendor.lines().anyMatch(line -> line.startsWith("  test")), byVendor);
        // The reported charge is a total the vendor did not split, and its source is named.
        assertTrue(byVendor.contains(UsageCostSummary.VENDOR_REPORTED), byVendor);
        assertTrue(byVendor.contains("vendor-reported"), byVendor);

        String byAccount = UsageCostCommand.render(query(GroupBy.account), new Scan(entries, 3, 0, 0), ZoneOffset.UTC, false);
        assertTrue(byAccount.lines().anyMatch(line -> line.startsWith("  " + UsageAccounts.label(key))), byAccount);
        assertTrue(byAccount.lines().anyMatch(line -> line.startsWith("  (account not known)")), byAccount);
        assertFalse(byAccount.contains("sk-or-test"), "never the key itself");

        // What recorded each request: Kompile's own chats here, Claude Code's telemetry for the other.
        entries.add(TokenUsageJournal.priced(new Entry(T0.plusSeconds(300), "cc-session", PROJECT, null, "anthropic",
                "claude-sonnet-4-5", 100, 10, 0, 0, null, 0, Detail.of(0, 0, "otel:claude-code")), catalog()));
        String bySource = UsageCostCommand.render(query(GroupBy.source), new Scan(entries, 4, 0, 0), ZoneOffset.UTC, false);
        assertTrue(bySource.lines().anyMatch(line -> line.startsWith("  otel:claude-code")), bySource);
        assertTrue(bySource.lines().anyMatch(line -> line.startsWith("  kompile")), bySource);

        // The chat words parse to the new groupings.
        for (String word : List.of("accounts", "vendors", "sources")) {
            String chat = UsageCostCommand.chatReport(word, Path.of(PROJECT), "chat-C", temp.resolve("none"));
            assertFalse(chat.contains("Invalid value"), chat);
            assertTrue(chat.contains("No model requests journaled"), chat);
        }
    }

    @Test
    void aChatsOwnRequestsWithNoRecordedAgentGroupAsTheMainChatNotAsUnreported() throws Exception {
        List<Entry> entries = new ArrayList<>();
        entries.add(TokenUsageJournal.priced(new Entry(T0, "chat-old", PROJECT, null, "test", "fixture-m",
                100, 10, 0, 0), catalog()));
        entries.add(TokenUsageJournal.priced(new Entry(T0.plusSeconds(10), "sub-old", PROJECT, null, "test",
                "fixture-m", 100, 10, 0, 0, "chat-old", 0), catalog()));
        String byAgent = UsageCostCommand.render(query(GroupBy.agent), new Scan(entries, 2, 0, 0), ZoneOffset.UTC, false);
        assertTrue(byAgent.lines().anyMatch(line -> line.startsWith("  " + UsageCostCommand.MAIN_CHAT_LABEL)), byAgent);
        // A subagent that did not report its agent is still a subagent, never the chat.
        assertTrue(byAgent.lines().anyMatch(line -> line.startsWith("  (agent not reported)")), byAgent);
    }

    @Test
    void aSecondDimensionSplitsEachRowSubagentsIncludedAndOnlyKeyedDimensionsComeSecond() throws Exception {
        List<Entry> entries = new ArrayList<>(fixture(catalog()));
        entries.add(TokenUsageJournal.priced(new Entry(T0.plusSeconds(150), "sub-2", PROJECT, "explore", "test",
                "fixture-small", 2000, 0, 0, 0, "chat-A", 0, Detail.of(0, 0, Detail.SOURCE_KOMPILE)), catalog()));
        Query query = new Query(T0.minusSeconds(3_600), T0.plusSeconds(3_600), PROJECT, null, GroupBy.session, GroupBy.model);
        String text = UsageCostCommand.render(query, new Scan(entries, 2, 0, 0), ZoneOffset.UTC, false);
        assertTrue(text.contains("each split by model (subagents included)"), text);
        List<String> lines = text.lines().toList();
        int chatA = lines.indexOf(lines.stream().filter(l -> l.startsWith("  chat-A")).findFirst().orElseThrow());
        // chat-A's two requests and sub-1's are fixture-m; sub-2's is fixture-small ($0.0020 at $1/M input).
        String m = lines.stream().skip(chatA).filter(l -> l.contains("· fixture-m")).findFirst().orElseThrow();
        String small = lines.stream().skip(chatA).filter(l -> l.contains("· fixture-small")).findFirst().orElseThrow();
        assertTrue(m.matches(".*·\\s+fixture-m\\s+3\\s.*"), m);
        assertTrue(small.matches(".*·\\s+fixture-small\\s+1\\s.*\\$0\\.0020.*"), small);

        JsonNode root = new ObjectMapper().readTree(UsageCostCommand.render(query, new Scan(entries, 2, 0, 0), ZoneOffset.UTC, true));
        assertEquals("model", root.path("then").asText());
        JsonNode chatARow = null;
        for (JsonNode row : root.path("rows")) if ("chat-A".equals(row.path("key").asText())) chatARow = row;
        assertNotNull(chatARow);
        assertEquals(2, chatARow.path("parts").size());

        assertNull(UsageCostCommand.secondDimension(List.of(GroupBy.turn)));
        assertEquals(GroupBy.model, UsageCostCommand.secondDimension(List.of(GroupBy.turn, GroupBy.model)));
        for (List<GroupBy> bad : List.of(List.of(GroupBy.model, GroupBy.turn), List.of(GroupBy.model, GroupBy.session),
                List.of(GroupBy.model, GroupBy.model), List.of(GroupBy.turn, GroupBy.model, GroupBy.agent))) {
            assertThrows(IllegalArgumentException.class, () -> UsageCostCommand.secondDimension(bad), bad.toString());
        }
        // "/cost turns models" is each of this chat's messages split by model; a bad pair is explained, not thrown.
        String chat = UsageCostCommand.chatReport("models turns", Path.of(PROJECT), "chat-C", temp.resolve("none"));
        assertTrue(chat.contains("No model requests journaled"), chat);
        String refused = UsageCostCommand.chatReport("--by model,turn", Path.of(PROJECT), "chat-C", temp.resolve("none"));
        assertTrue(refused.contains("can only come first"), refused);
    }

    @Test
    void sessionFilterKeepsTheChatAndItsSubagentsOnly() throws Exception {
        List<Entry> scoped = UsageCostCommand.scoped(fixture(catalog()), "chat-A");
        assertEquals(3, scoped.size());
        assertTrue(scoped.stream().noneMatch(entry -> entry.sessionId().equals("chat-B")));
    }

    @Test
    void anAllUnpricedWindowSaysSoInsteadOfShowingZeroDollars() {
        Entry unpriced = new Entry(T0, "chat-x", PROJECT, "coder", "nobody", "mystery", 1, 1, 0, 0);
        String text = UsageCostCommand.render(query(GroupBy.session), new Scan(List.of(unpriced), 1, 0, 0),
                ZoneOffset.UTC, false);
        assertTrue(text.contains("unpriced: no request matched a price rule"), text);
        assertFalse(text.contains("$0.00"), text);
    }

    @Test
    void sinceAcceptsMinutesHoursDaysAndWeeksAndRejectsOtherUnits() {
        assertEquals(Duration.ofMinutes(90), UsageCostCommand.parseSince("90m"));
        assertEquals(Duration.ofHours(24), UsageCostCommand.parseSince("24h"));
        assertEquals(Duration.ofDays(7), UsageCostCommand.parseSince("7d"));
        assertEquals(Duration.ofDays(14), UsageCostCommand.parseSince("2w"));
        assertThrows(IllegalArgumentException.class, () -> UsageCostCommand.parseSince("3y"));
        assertThrows(IllegalArgumentException.class, () -> UsageCostCommand.parseSince("0h"));
        assertThrows(IllegalArgumentException.class, () -> UsageCostCommand.parseSince("999999d"));
    }

    private Query filtered(GroupBy by, UsageCostCommand.Filters filters) {
        return new Query(T0.minusSeconds(3_600), T0.plusSeconds(3_600), PROJECT, null, by, null, filters);
    }

    private String rendered(GroupBy by, UsageCostCommand.Filters filters) throws Exception {
        return UsageCostCommand.render(filtered(by, filters), new Scan(fixture(catalog()), 0, 0, 0), ZoneOffset.UTC, false);
    }

    @Test
    void theSubagentsAndMainRoleFiltersSplitSubagentSpendFromTheLaunchingChats() throws Exception {
        UsageCostCommand.Filters subagents = new UsageCostCommand.Filters(
                List.of(), List.of(), List.of(), List.of(), UsageCostCommand.Role.subagents);
        String subs = rendered(GroupBy.agent, subagents);
        assertTrue(subs.contains("Filter: subagents only"), subs);
        assertTrue(subs.contains("Requests   1"), subs);         // only sub-1
        assertTrue(subs.lines().anyMatch(line -> line.startsWith("  explore")), subs);
        assertFalse(subs.lines().anyMatch(line -> line.startsWith("  coder")), subs);

        UsageCostCommand.Filters main = new UsageCostCommand.Filters(
                List.of(), List.of(), List.of(), List.of(), UsageCostCommand.Role.main);
        String own = rendered(GroupBy.agent, main);
        assertTrue(own.contains("Filter: main chat only"), own);
        assertTrue(own.contains("Requests   3"), own);           // chat-A x2 + chat-B
        assertFalse(own.contains("explore"), own);
    }

    @Test
    void valueFiltersNarrowToOneAgentOrModel() throws Exception {
        String agent = rendered(GroupBy.session, new UsageCostCommand.Filters(
                List.of("explore"), List.of(), List.of(), List.of(), UsageCostCommand.Role.any));
        assertTrue(agent.contains("Filter: agent~explore"), agent);
        assertTrue(agent.contains("Requests   1"), agent);

        String model = rendered(GroupBy.model, new UsageCostCommand.Filters(
                List.of(), List.of("unknown"), List.of(), List.of(), UsageCostCommand.Role.any));
        assertTrue(model.contains("Requests   1"), model);
        assertTrue(model.lines().anyMatch(line -> line.startsWith("  unknown-model")), model);
        assertFalse(model.contains("fixture-m"), model);
    }

    @Test
    void chatParsesTheNewFilterWordsAndRefusesSubagentsWithMain() {
        for (String word : List.of("subagents", "main", "agent=coder", "model=fixture-m", "vendor=test", "account=foo")) {
            String chat = UsageCostCommand.chatReport(word, Path.of(PROJECT), "chat-C", temp.resolve("none"));
            assertFalse(chat.contains("Invalid value") || chat.contains("Unknown option"), word + " -> " + chat);
            assertTrue(chat.contains("No model requests journaled"), word + " -> " + chat);
        }
        String both = UsageCostCommand.chatReport("subagents main", Path.of(PROJECT), "chat-C", temp.resolve("none"));
        assertTrue(both.contains("cannot be combined"), both);
    }

    @Test
    void groupsCostByPrecedingToolAndRoundTripsToolsInJournal() throws Exception {
        ModelPriceCatalog catalog = catalog();
        Path journal = TokenUsageJournal.pathFor(temp, "chat-tools");
        Entry initial = new Entry(T0, "chat-tools", PROJECT, "coder", "test", "fixture-m",
                1000, 100, 0, 0, null, 0,
                Detail.of(0, 0, Detail.SOURCE_KOMPILE).withTurn(T0, "Inspect project"));
        Entry afterRead = new Entry(T0.plusSeconds(10), "chat-tools", PROJECT, "coder", "test", "fixture-m",
                2000, 200, 0, 0, null, 0,
                Detail.of(0, 0, Detail.SOURCE_KOMPILE).withTurn(T0, "Inspect project").withTools(List.of("read", "read")));
        Entry afterBatch = new Entry(T0.plusSeconds(20), "chat-tools", PROJECT, "coder", "test", "fixture-m",
                3000, 300, 0, 0, null, 0,
                Detail.of(0, 0, Detail.SOURCE_KOMPILE).withTurn(T0, "Inspect project").withTools(List.of("grep", "edit")));
        TokenUsageJournal.append(journal, initial, catalog);
        TokenUsageJournal.append(journal, afterRead, catalog);
        TokenUsageJournal.append(journal, afterBatch, catalog);

        Scan scan = TokenUsageJournal.read(temp, PROJECT, T0.minusSeconds(60), T0.plusSeconds(60), catalog);
        assertEquals(3, scan.entries().size());
        assertEquals(List.of("read", "read"), scan.entries().get(1).detail().tools());
        assertEquals(List.of("grep", "edit"), scan.entries().get(2).detail().tools());

        String byTool = UsageCostCommand.render(
                new Query(T0.minusSeconds(60), T0.plusSeconds(60), PROJECT, null, GroupBy.tool, null),
                scan, ZoneOffset.UTC, false);
        assertTrue(byTool.contains("By preceding tool"), byTool);
        assertTrue(byTool.lines().anyMatch(l -> l.startsWith("  read")), byTool);
        assertTrue(byTool.lines().anyMatch(l -> l.startsWith("  edit + grep")), byTool);
        assertTrue(byTool.lines().anyMatch(l -> l.startsWith("  (no preceding tool)")), byTool);

        String shorthand = UsageCostCommand.chatReport("session tools", Path.of(PROJECT), "chat-tools", temp);
        assertFalse(shorthand.contains("Invalid value"), shorthand);
        assertTrue(shorthand.contains("By preceding tool"), shorthand);
        assertTrue(shorthand.lines().anyMatch(l -> l.startsWith("  read")), shorthand);
    }
}
