package ai.kompile.cli.main.chat;

import ai.kompile.cli.main.usage.UsageCostSummary;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TokenUsageJournalTest {
    @TempDir Path root;

    @Test void metricsJournalEachRequestWithTheModelActiveAtThatTime() throws Exception {
        Path conversations = root.resolve("conversations");
        Path project = root.resolve("project");
        ChatSessionMetrics metrics = new ChatSessionMetrics("chat-1");
        metrics.setAgentName("coder");
        metrics.setProvider("anthropic");
        metrics.setModel("model-a");
        metrics.enableUsageJournal(TokenUsageJournal.pathFor(conversations, "chat-1"), project);
        metrics.recordTokenUsage(100, 20, 5, 1);
        metrics.recordTokenUsage(0, 0, 0, 0); // nothing reported: nothing journaled
        metrics.setModel("model-b");
        metrics.recordTokenUsage(7, 3, 0, 0);

        var scan = TokenUsageJournal.read(conversations, project.toString(),
                Instant.now().minus(Duration.ofMinutes(1)), Instant.now().plusSeconds(1));
        List<TokenUsageJournal.Entry> entries = scan.entries();
        assertEquals(2, entries.size());
        assertEquals("model-a", entries.get(0).model());
        assertEquals(126, entries.get(0).total());
        assertEquals("coder", entries.get(0).agent());
        assertEquals("anthropic", entries.get(0).provider());
        assertEquals("model-b", entries.get(1).model());
        assertEquals(10, entries.get(1).total());
        assertEquals(1, scan.sessionFiles());
    }

    @Test void whoPaidAndThePlanChargeAreJournaledWithTheirRequestOnly() throws Exception {
        Path conversations = root.resolve("conversations");
        Path project = root.resolve("project");
        ChatSessionMetrics metrics = new ChatSessionMetrics("chat-go");
        metrics.setProvider("opencode");
        metrics.setModel("opencode-go/qwen4-max");
        metrics.enableUsageJournal(TokenUsageJournal.pathFor(conversations, "chat-go"), project);
        metrics.recordPlanCharge("go-plus", 0.6);
        metrics.recordTokenUsage(1000, 200, 0, 0);
        metrics.recordTokenUsage(10, 2, 0, 0); // the next request said nothing: no charge carried over
        metrics.recordPlanCharge("balance", null);
        metrics.recordTokenUsage(5, 1, 0, 0);

        List<TokenUsageJournal.Entry> entries = TokenUsageJournal.read(conversations, project.toString(),
                Instant.now().minus(Duration.ofMinutes(1)), Instant.now().plusSeconds(1)).entries();
        assertEquals(3, entries.size());
        assertEquals(new TokenUsageJournal.PlanCharge("go-plus", 0.6), entries.get(0).detail().planCharge());
        assertNull(entries.get(1).detail().planCharge());
        assertEquals(new TokenUsageJournal.PlanCharge("balance", null), entries.get(2).detail().planCharge());
        assertNull(TokenUsageJournal.PlanCharge.of(" ", -1.0), "neither said: no charge");
    }

    @Test void aChargeTheVendorReportedPricesARouteTheTableDoesNotAndATablePriceStillWins() throws Exception {
        Path conversations = root.resolve("conversations");
        Path project = root.resolve("project");
        ChatSessionMetrics metrics = new ChatSessionMetrics("chat-3");
        metrics.setProvider("openrouter");
        metrics.setModel("vendor/model-x");
        metrics.enableUsageJournal(TokenUsageJournal.pathFor(conversations, "chat-3"), project);
        metrics.recordVendorCost(0.25);
        metrics.recordTokenUsage(1000, 200, 0, 0);
        metrics.recordTokenUsage(10, 2, 0, 0); // no charge reported for this one: unpriced, never $0
        metrics.setProvider("anthropic");
        metrics.setModel("claude-sonnet-4-5");
        metrics.recordVendorCost(99);
        metrics.recordTokenUsage(1000, 0, 0, 0);

        List<TokenUsageJournal.Entry> entries = TokenUsageJournal.read(conversations, project.toString(),
                Instant.now().minus(Duration.ofMinutes(1)), Instant.now().plusSeconds(1)).entries();
        assertEquals(3, entries.size());
        assertEquals(0.25, entries.get(0).costUsd().doubleValue(), 1e-12);
        assertTrue(entries.get(0).detail().cost().vendorReported());
        assertEquals(0.25, entries.get(0).detail().vendorCostUsd().doubleValue(), 1e-12);
        assertNull(entries.get(1).costUsd(), "a request with no reported charge and no price stays unpriced");
        assertFalse(entries.get(2).detail().cost().vendorReported(), "the price table wins where it has a rule");
        assertNotEquals(99.0, entries.get(2).costUsd().doubleValue(), 1e-9);
        assertEquals(99.0, entries.get(2).detail().vendorCostUsd().doubleValue(), 1e-12, "kept for comparison");
        assertEquals(2, metrics.getPricedRequestCount());
        assertEquals(1, metrics.getUnpricedRequestCount());

        UsageCostSummary summary = UsageCostSummary.of(entries);
        assertEquals(0.25, summary.components().get(UsageCostSummary.VENDOR_REPORTED), 1e-12);
        assertEquals(1, summary.vendorCompared(), "a reported charge that is the cost compares with nothing");
    }

    @Test void eachRecordedRequestTellsTheUsageListenerSoALongTurnCanRefreshItsQuota() {
        ChatSessionMetrics metrics = new ChatSessionMetrics("chat-9");
        AtomicInteger heard = new AtomicInteger();
        metrics.setUsageRecordedListener(heard::incrementAndGet);
        metrics.recordTokenUsage(10, 2, 0, 0);
        metrics.recordTokenUsage(5, 1, 0, 0);
        assertEquals(2, heard.get(), "once per request, mid-turn included");

        metrics.setUsageRecordedListener(() -> { throw new IllegalStateException("sampler down"); });
        metrics.recordTokenUsage(1, 1, 0, 0);
        assertEquals(16, metrics.getInputTokens(), "a failing listener never loses usage");
        assertEquals(4, metrics.getOutputTokens());
    }

    @Test void metricsWithoutAJournalWriteNothing() {
        Path conversations = root.resolve("conversations");
        new ChatSessionMetrics("chat-2").recordTokenUsage(10, 10, 0, 0);
        assertFalse(Files.exists(TokenUsageJournal.pathFor(conversations, "chat-2")));
    }

    @Test void readKeepsOnlyThisProjectAndWindowAndCountsMalformedLines() throws Exception {
        Path conversations = root.resolve("conversations");
        Instant now = Instant.now();
        String project = root.resolve("project").toString();
        Path journal = TokenUsageJournal.pathFor(conversations, "chat-3");
        TokenUsageJournal.append(journal, entry(now.minus(Duration.ofDays(1)), "chat-3", project, "m"));
        TokenUsageJournal.append(journal, entry(now.minus(Duration.ofDays(9)), "chat-3", project, "m"));
        TokenUsageJournal.append(journal, entry(now.minus(Duration.ofHours(1)), "chat-3", root.resolve("other").toString(), "m"));
        Files.writeString(journal, "{not json\n", StandardOpenOption.APPEND);

        var scan = TokenUsageJournal.read(conversations, project + "/./", now.minus(Duration.ofDays(7)), now);
        assertEquals(1, scan.entries().size());
        assertEquals(1, scan.malformedLines());
    }

    @Test void journalsUntouchedSinceTheWindowStartAreNotOpened() throws Exception {
        Path conversations = root.resolve("conversations");
        Instant now = Instant.now();
        String project = root.resolve("project").toString();
        Path stale = TokenUsageJournal.pathFor(conversations, "old-chat");
        TokenUsageJournal.append(stale, entry(now.minus(Duration.ofDays(30)), "old-chat", project, "m"));
        Files.setLastModifiedTime(stale, java.nio.file.attribute.FileTime.from(now.minus(Duration.ofDays(30))));

        var scan = TokenUsageJournal.read(conversations, project, now.minus(Duration.ofDays(7)), now);
        assertEquals(0, scan.sessionFiles());
        assertTrue(scan.entries().isEmpty());
    }

    @Test void subagentFieldsRoundTripAndOldLinesStillParse() throws Exception {
        Path conversations = root.resolve("conversations");
        String project = root.resolve("project").toString();
        Instant now = Instant.now();
        TokenUsageJournal.append(TokenUsageJournal.pathFor(conversations, "subagent-x"), new TokenUsageJournal.Entry(
                now, "subagent-x", project, "coder", "openai", "m", 10, 1, 0, 0, "chat-1", 4_500));
        Files.writeString(TokenUsageJournal.pathFor(conversations, "chat-old"), "{\"at\":\"" + now
                + "\",\"sessionId\":\"chat-old\",\"projectDirectory\":\"" + project + "\",\"input\":3,\"output\":1}\n");

        var entries = TokenUsageJournal.read(conversations, project, now.minusSeconds(60), now.plusSeconds(5)).entries();
        var child = entries.stream().filter(e -> e.sessionId().equals("subagent-x")).findFirst().orElseThrow();
        assertTrue(child.subagent());
        assertEquals("chat-1", child.parentSessionId());
        assertEquals(4_500, child.activeMs());
        var old = entries.stream().filter(e -> e.sessionId().equals("chat-old")).findFirst().orElseThrow();
        assertFalse(old.subagent());
        assertEquals(0, old.activeMs());
    }

    @Test void tokenDashboardsShowEachSubagentsTokensAndModelTime() {
        Instant now = Instant.now();
        String project = root.resolve("project").toString();
        var scan = new TokenUsageJournal.Scan(List.of(
                new TokenUsageJournal.Entry(now.minusSeconds(300), "chat-1", project, "chat", "anthropic", "main-model",
                        1_000, 100, 0, 0),
                new TokenUsageJournal.Entry(now.minusSeconds(200), "subagent-big", project, "architect", "openai",
                        "child-model", 5_000, 500, 20_000, 0, "chat-1", 4_000),
                new TokenUsageJournal.Entry(now.minusSeconds(80), "subagent-big", project, "architect", "openai",
                        "child-model", 3_000, 300, 0, 0, "chat-1", 3_000),
                new TokenUsageJournal.Entry(now.minusSeconds(60), "subagent-small", project, "reviewer", "claude",
                        "small-model", 100, 10, 0, 0, "chat-1", 0)), 3, 0, 0);

        String totals = TokenUsageTimelineReport.projectTotals(scan, project, now.minusSeconds(3600), now, java.time.ZoneOffset.UTC);
        assertTrue(totals.contains("requests across 1 chats and 2 subagent runs"), totals);
        assertTrue(totals.contains("Subagents · 2 runs"), totals);
        assertTrue(totals.contains("model time 7s"), totals);
        String bigRow = totals.lines().filter(line -> line.contains("subagent-big")).findFirst().orElseThrow();
        assertTrue(bigRow.contains("architect") && bigRow.contains("child-model") && bigRow.contains("28.8K"), bigRow);
        assertTrue(bigRow.contains("7s") && bigRow.contains("2m 0s") && bigRow.contains("chat-1"), bigRow);
        assertTrue(totals.indexOf("subagent-big") < totals.indexOf("subagent-small"), "largest run first");
        String smallRow = totals.lines().filter(line -> line.contains("subagent-small")).findFirst().orElseThrow();
        assertTrue(smallRow.contains(" - "), "no measured model time renders as -, never as 0: " + smallRow);

        String timeline = TokenUsageTimelineReport.render(scan, project, now.minusSeconds(3600), now, java.time.ZoneOffset.UTC);
        assertTrue(timeline.contains("across 1 chats and 2 subagent runs"), timeline);
        assertTrue(timeline.contains("Subagents · 2 runs"), timeline);
    }

    @Test void reportsWithoutSubagentsAreUnchanged() {
        Instant now = Instant.now();
        String project = root.resolve("project").toString();
        var scan = new TokenUsageJournal.Scan(List.of(entry(now.minusSeconds(60), "chat-1", project, "m")), 1, 0, 0);
        String totals = TokenUsageTimelineReport.projectTotals(scan, project, now.minusSeconds(3600), now, java.time.ZoneOffset.UTC);
        assertTrue(totals.contains("1 requests across 1 chats\n"), totals);
        assertFalse(totals.contains("Subagents"), totals);
    }

    static TokenUsageJournal.Entry entry(Instant at, String session, String project, String model) {
        return new TokenUsageJournal.Entry(at, session, project, "coder", "anthropic", model, 1000, 200, 50, 0);
    }
}
