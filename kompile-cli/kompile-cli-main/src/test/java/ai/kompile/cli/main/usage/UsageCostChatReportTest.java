package ai.kompile.cli.main.usage;

import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.TokenUsageJournal.Entry;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class UsageCostChatReportTest {
    @TempDir Path temp;

    private static void request(Path conversations, String session, Path project, Instant at) throws Exception {
        TokenUsageJournal.append(TokenUsageJournal.pathFor(conversations, session),
                new Entry(at, session, project.toString(), "coder", "anthropic", "claude-opus-5-5", 10, 10, 0, 0));
    }

    @Test
    void costInChatReportsThisProjectAndTakesABareWindowAndSession() throws Exception {
        Path conversations = temp.resolve("conversations");
        Path project = temp.resolve("project");
        Instant now = Instant.now();
        request(conversations, "chat-1", project, now.minus(Duration.ofHours(30)));
        request(conversations, "chat-1", project, now.minusSeconds(60));
        request(conversations, "chat-2", project, now.minusSeconds(60));
        request(conversations, "chat-3", temp.resolve("other-project"), now.minusSeconds(60));

        String day = UsageCostCommand.chatReport("", project, "chat-1", conversations);
        assertTrue(day.contains("Model usage"), day);
        assertTrue(day.contains("Requests   2  ("), "default: last 24h, this project only\n" + day);

        String week = UsageCostCommand.chatReport("7d", project, "chat-1", conversations);
        assertTrue(week.contains("Requests   3  ("), "a bare window is --since\n" + week);

        String session = UsageCostCommand.chatReport("7d session", project, "chat-1", conversations);
        assertTrue(session.contains("Requests   2  ("), "session = this chat only\n" + session);

        String all = UsageCostCommand.chatReport("--all-projects", project, "chat-1", conversations);
        assertTrue(all.contains("Requests   3  ("), "--all-projects widens past this project\n" + all);

        assertTrue(UsageCostCommand.chatReport("--by model", project, "chat-1", conversations)
                .contains("claude-opus-5-5"));
    }

    private static void turnRequest(Path conversations, String session, String parent, Path project, Instant at,
                                    Instant turnAt, String message, long output) throws Exception {
        TokenUsageJournal.append(TokenUsageJournal.pathFor(conversations, session),
                new Entry(at, session, project.toString(), "coder", "anthropic", "claude-opus-5-5", 10, output, 0, 0,
                        parent, 0, TokenUsageJournal.Detail.of(0, 0, TokenUsageJournal.Detail.SOURCE_KOMPILE)
                        .withTurn(turnAt, message)));
    }

    @Test
    void turnsListEachMessageOfThisChatWithItsSubagentsByWhenTheyRan() throws Exception {
        Path conversations = temp.resolve("conversations");
        Path project = temp.resolve("project");
        Instant first = Instant.now().minus(Duration.ofMinutes(30));
        Instant second = first.plus(Duration.ofMinutes(10));
        turnRequest(conversations, "chat-1", null, project, first.plusSeconds(5), first, "Fix the build\nplease", 100);
        turnRequest(conversations, "chat-1", null, project, first.plusSeconds(9), first, "Fix the build", 100);
        turnRequest(conversations, "chat-1", null, project, second.plusSeconds(5), second, "Now write the tests", 100);
        // A worker of chat-1 that ran during the first message, and one during the second.
        turnRequest(conversations, "sub-a", "chat-1", project, first.plusSeconds(60), null, null, 100);
        turnRequest(conversations, "sub-b", "chat-1", project, second.plusSeconds(60), null, null, 100);
        turnRequest(conversations, "chat-2", null, project, first.plusSeconds(5), first, "another chat", 100);

        String text = UsageCostCommand.chatReport("turns", project, "chat-1", conversations);

        assertTrue(text.contains("By message, oldest first"), text);
        int fix = text.indexOf("Fix the build");
        int tests = text.indexOf("Now write the tests");
        assertTrue(fix > 0 && tests > fix, "one row per message, oldest first\n" + text);
        assertFalse(text.contains("please"), "the label is the message's first line\n" + text);
        assertFalse(text.contains("another chat"), "turns is this chat only\n" + text);
        String fixRow = text.substring(fix, text.indexOf('\n', fix));
        // REQ then INPUT: nothing here is charged per token, so there is no UNPRICED column.
        assertTrue(fixRow.matches(".*\\s2\\s+20\\s.*"), "both requests of the first message\n" + fixRow);
        String afterFix = text.substring(text.indexOf('\n', fix) + 1);
        assertTrue(afterFix.startsWith("    └ subagents (1 run)"), "its worker rolls up under it\n" + text);
        String afterTests = text.substring(text.indexOf('\n', tests) + 1);
        assertTrue(afterTests.startsWith("    └ subagents (1 run)"), text);
    }

    @Test
    void anExactRangeSelectsOnlyItsRequests() throws Exception {
        Path conversations = temp.resolve("conversations");
        Path project = temp.resolve("project");
        ZoneId zone = ZoneId.systemDefault();
        LocalDate today = LocalDate.now(zone);
        Instant yesterdayNoon = today.minusDays(1).atTime(12, 0).atZone(zone).toInstant();
        request(conversations, "chat-1", project, yesterdayNoon);
        request(conversations, "chat-1", project, today.minusDays(3).atTime(12, 0).atZone(zone).toInstant());
        Instant midnight = today.atStartOfDay(zone).toInstant();
        Instant recent = Instant.now().minusSeconds(30);
        request(conversations, "chat-1", project, recent.isAfter(midnight) ? recent : midnight.plusMillis(1));

        String yesterday = UsageCostCommand.chatReport("yesterday", project, "chat-1", conversations);
        assertTrue(yesterday.contains("Requests   1  ("), yesterday);
        String range = UsageCostCommand.chatReport("--from " + today.minusDays(3) + " --to " + today.minusDays(1),
                project, "chat-1", conversations);
        assertTrue(range.contains("Requests   2  ("), "a bare --to date includes that day\n" + range);
        String hours = UsageCostCommand.chatReport("--from " + today.minusDays(1) + "T11:00 --to "
                + today.minusDays(1) + "T13:00", project, "chat-1", conversations);
        assertTrue(hours.contains("Requests   1  ("), hours);
        assertTrue(UsageCostCommand.chatReport("today", project, "chat-1", conversations).contains("Requests   1  ("));
    }

    @Test
    void rangeBoundsParseDatesTimesInstantsAndDayWords() {
        ZoneId zone = ZoneOffset.UTC;
        Instant now = Instant.parse("2026-11-22T06:00:00Z");
        assertEquals(Instant.parse("2026-11-21T00:00:00Z"), UsageCostCommand.bound("2026-11-21", zone, now, false));
        assertEquals(Instant.parse("2026-11-22T00:00:00Z"), UsageCostCommand.bound("2026-11-21", zone, now, true));
        assertEquals(Instant.parse("2026-11-21T14:30:00Z"), UsageCostCommand.bound("2026-11-21T14:30", zone, now, false));
        assertEquals(Instant.parse("2026-11-21T05:30:00Z"),
                UsageCostCommand.bound("2026-11-21T14:30+09:00", zone, now, false));
        assertEquals(Instant.parse("2026-11-22T00:00:00Z"), UsageCostCommand.bound("today", zone, now, false));
        assertEquals(Instant.parse("2026-11-21T00:00:00Z"), UsageCostCommand.bound("yesterday", zone, now, false));
        assertEquals(now, UsageCostCommand.bound("now", zone, now, true));
        assertThrows(IllegalArgumentException.class, () -> UsageCostCommand.bound("last tuesday", zone, now, false));
    }

    @Test
    void badArgumentsAnswerWithUsageInsteadOfAReport() {
        Path conversations = temp.resolve("conversations");
        for (String args : new String[] {"--bogus", "--by colour", "--help", "0d", "--from someday",
                "--from 2026-11-21 --to 2026-11-20"}) {
            String text = UsageCostCommand.chatReport(args, temp, "chat-1", conversations);
            assertTrue(text.contains(UsageCostCommand.CHAT_USAGE), args + "\n" + text);
        }
        String noSession = UsageCostCommand.chatReport("session", temp, null, conversations);
        assertTrue(noSession.contains("no session id"), noSession);
    }

    @Test
    void chatShorthandWordsSupportAgentsDaysAndSessionsBreakdowns() throws Exception {
        Path conversations = temp.resolve("conversations-words");
        Path project = temp.resolve("project");
        request(conversations, "chat-1", project, Instant.now().minusSeconds(60));

        assertTrue(UsageCostCommand.chatReport("agents", project, "chat-1", conversations).contains("By agent"));
        assertTrue(UsageCostCommand.chatReport("days", project, "chat-1", conversations).contains("By day"));
        assertTrue(UsageCostCommand.chatReport("sessions", project, "chat-1", conversations).contains("By session"));
        assertTrue(UsageCostCommand.chatReport("models agents", project, "chat-1", conversations)
                .contains("each split by agent"));
    }
}
