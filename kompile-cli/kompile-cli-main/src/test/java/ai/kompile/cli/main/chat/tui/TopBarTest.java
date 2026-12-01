package ai.kompile.cli.main.chat.tui;

import ai.kompile.cli.main.chat.ChatSessionMetrics;
import ai.kompile.utils.AnsiConstants;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TopBarTest {
    @Test
    void labelsSessionUsageAndIncludesAllInputInItsArithmetic() {
        var metrics = new ChatSessionMetrics("top-bar");
        metrics.recordTokenUsage(100, 50, 800, 100);
        var bar = new TopBar(new Object());
        bar.setTokenSummary(metrics.compactTokenSummary());
        String row = tokenRow(bar, 100);
        assertTrue(row.contains("session tokens: ↑1,000 ↓50 Σ1,050"), row);
        assertEquals(99, row.length());
    }

    @Test
    void exactlyFittingUsageDoesNotLoseItsLastDigit() {
        var bar = new TopBar(new Object());
        bar.setTokenSummary("↑10 ↓5 Σ15");
        String expected = "session tokens: ↑10 ↓5 Σ15";
        assertEquals(expected, tokenRow(bar, expected.length() + 1));
    }

    @Test
    void longSessionAndJudgeTotalsStayInsideReservedRow() {
        var bar = new TopBar(new Object());
        bar.setTokenSummary("↑1,000,000 ↓500,000 Σ1,500,000 · 10 compact");
        bar.setJudgeTokenSummary("100 calls · ↑1,000,000 ↓500,000 Σ1,500,000");
        for (int width : new int[] {1, 20, 80}) {
            String row = tokenRow(bar, width);
            assertEquals(Math.max(1, width - 1), row.length(), row);
            assertTrue(row.endsWith("…"), row);
        }
    }

    @Test
    void contextWindowIsSeparateFromBillingAndTakesPriorityOnNarrowTerminals() {
        var bar = new TopBar(new Object());
        bar.setContextSummary("120,000/200,000 60% last input");
        bar.setTokenSummary("↑1,000,000 ↓500,000 Σ1,500,000");
        String wide = tokenRow(bar, 120);
        assertTrue(wide.contains("context: 120,000/200,000 60% last input"), wide);
        assertTrue(wide.contains("session tokens: ↑1,000,000 ↓500,000 Σ1,500,000"), wide);
        String narrow = tokenRow(bar, 60);
        assertTrue(narrow.startsWith("context: 120,000/200,000 60% last input"), narrow);
        assertEquals(59, narrow.length());
        assertTrue(narrow.endsWith("…"));
        bar.setAlert("Connection lost");
        assertTrue(tokenRow(bar, 80).contains("Connection lost"));
        bar.setAlert("");
        assertTrue(tokenRow(bar, 80).contains("context:"));
    }

    @Test
    void buildLaneIndicatorRendersRightAlignedOnTheRowBelowSessionTokens() {
        var bar = new TopBar(new Object());
        bar.setTokenSummary("↑10 ↓5 Σ15");
        bar.setBuildActivitySummary("build qwen-coder(mvn -pl :cli) · +2 queued");
        String row2 = tokenRow(bar, 80);
        assertTrue(row2.contains("session tokens: ↑10 ↓5 Σ15"), row2);
        String row3 = rowByNumber(bar, 80, 3);
        assertTrue(row3.contains("⚒"), row3);
        assertTrue(row3.contains("build qwen-coder(mvn -pl :cli) · +2 queued"), row3);
        assertTrue(row3.startsWith(" "), row3);
        assertEquals(79, row3.length(), row3);
        // Idle: the row reserves its space but shows nothing.
        bar.setBuildActivitySummary("");
        assertEquals(79, rowByNumber(bar, 80, 3).length());
        assertTrue(rowByNumber(bar, 80, 3).isBlank());
    }

    @Test
    void longBuildActivitySummaryIsClippedWithinOneRow() {
        var bar = new TopBar(new Object());
        bar.setBuildActivitySummary(("agent-" + "x".repeat(60) + "(mvn package) · ").repeat(4));
        for (int width : new int[] {1, 20, 60, 80}) {
            String row = rowByNumber(bar, width, 3);
            assertTrue(new org.jline.utils.AttributedString(row).columnLength() <= Math.max(1, width - 1), row);
            assertTrue(row.chars().noneMatch(Character::isISOControl), row);
            if (width > 4) assertTrue(row.contains("⚒"), row);
        }
    }

    @Test
    void wrapsFullTitleAndAllowsScrollingWithoutTakingOverTheChat() {
        var title = new java.util.concurrent.atomic.AtomicReference<>("x".repeat(240) + " THE END");
        var bar = new TopBar(new Object());
        bar.setChatTitleSupplier(title::get);
        String full = AnsiConstants.stripAnsi(bar.render(40));
        assertTrue(full.contains("THE END"), full);
        int chrome = TopBar.BASE_ROWS + 1; // base rows plus the lane row a standalone bar draws
        assertTrue(bar.getHeight(40) > chrome + 1);
        bar.setMaxTitleRows(2);
        assertEquals(chrome + 2, bar.getHeight(40));
        assertTrue(bar.scrollTitle(1000, 40));
        assertTrue(AnsiConstants.stripAnsi(bar.render(40)).contains("THE END"));
        title.set("Renamed chat");
        assertEquals(chrome + 1, bar.getHeight(40));
        assertTrue(AnsiConstants.stripAnsi(bar.render(40)).contains("Chat: Renamed chat"));
        assertFalse(bar.scrollTitle(1, 40));
    }

    @Test
    void aDroppedLaneRowGivesItsRowBackAndTheTitleMovesUpIntoIt() {
        var bar = new TopBar(new Object());
        bar.setChatTitleSupplier(() -> "Short chat");
        bar.setBuildActivitySummary("build coder(mvn package)");
        assertEquals(TopBar.BASE_ROWS + 2, bar.getHeight(80));
        assertTrue(rowByNumber(bar, 80, 3).contains("⚒"));

        bar.setActivityRowShown(false);
        assertEquals(TopBar.BASE_ROWS + 1, bar.getHeight(80));
        assertEquals(bar.getHeight(80), bar.heightWithoutActivityRow(80));
        assertEquals(TopBar.BASE_ROWS, bar.firstTitleRow());
        assertTrue(rowByNumber(bar, 80, 3).contains("Chat: Short chat"), rowByNumber(bar, 80, 3));
        assertFalse(AnsiConstants.stripAnsi(bar.render(80)).contains("⚒"), "a dropped lane row draws nothing");
    }

    @Test
    void diagnosticControlsAndWideTextCannotEscapeTheNoticeRow() {
        var bar = new TopBar(new Object());
        bar.setAlert("\033[24;1H\b\u0007warning\r\n" + "界".repeat(100));
        for (int width : new int[] {1, 4, 20, 80}) {
            String row = tokenRow(bar, width);
            assertFalse(row.chars().anyMatch(Character::isISOControl), row);
            assertTrue(new org.jline.utils.AttributedString(row).columnLength() <= Math.max(0, width - 1), row);
        }
    }

    private static String tokenRow(TopBar bar, int width) {
        return rowByNumber(bar, width, 2);
    }

    private static String rowByNumber(TopBar bar, int width, int row) {
        String frame = bar.render(width);
        java.util.regex.Matcher start = java.util.regex.Pattern
                .compile("\\x1b\\[" + row + ";1H").matcher(frame);
        if (!start.find()) return "";
        String rest = frame.substring(start.end());
        java.util.regex.Matcher next = java.util.regex.Pattern
                .compile("\\x1b\\[[0-9]+;1H").matcher(rest);
        String slice = next.find() ? rest.substring(0, next.start()) : rest;
        return AnsiConstants.stripAnsi(slice);
    }
}
