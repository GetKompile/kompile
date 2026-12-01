/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.tui;

import ai.kompile.utils.AnsiConstants;
import ai.kompile.utils.StringUtils;

import java.io.PrintStream;
import java.util.List;
import java.util.function.Supplier;
import org.jline.utils.AttributedString;

import static ai.kompile.utils.AnsiConstants.*;

/**
 * Persistent top bar pinned to the first row of the terminal.
 * Shows the current agent name, session ID, mode, and key shortcuts.
 *
 * The top bar draws {@value #BASE_ROWS} base rows, the build/lane row when the layout grants
 * it, and wrapped, scrollable chat-title rows:
 * <pre>
 *   Row 1:  kompile  [claude]  session: cli-a1b2c3d4  passthrough  [plan]
 *   Row 2:  ⚠ transient alert / idle: context + session tokens (right-aligned)
 *   Row 3:  ⚒ build/lane indicator (right-aligned; blank when idle) — only when granted
 *   then:   chat-title rows
 *   last:   ─────────────────────────────────────────  (dim separator)
 * </pre>
 *
 * {@link #getHeight(int)} is the rows actually drawn; the TUI's layout pass decides whether the
 * lane row fits ({@link #setActivityRowShown(boolean)}) and the scroll region starts after it.
 */
public class TopBar {

    /** Rows drawn whatever the terminal size: the brand row, the alert/token row and the separator. */
    public static final int BASE_ROWS = 3;

    private volatile String agentName = "";
    private volatile String sessionId = "";
    private volatile String mode = "";
    private volatile boolean planningMode = false;
    private volatile boolean enforcerActive = false;
    private volatile String alert = "";
    private volatile String tokenSummary = "";
    private volatile String contextSummary = "";
    private volatile String judgeTokenSummary = "";
    private volatile String buildActivitySummary = "";
    /** Whether the build/lane row is drawn; a standalone bar draws it, the TUI layout may drop it. */
    private volatile boolean activityRowShown = true;
    private volatile int terminalWidth = 80;
    private volatile Supplier<String> chatTitleSupplier = () -> "";
    private int maxTitleRows = Integer.MAX_VALUE;
    private int titleOffset;
    private String lastTitle = "";

    public synchronized void setMaxTitleRows(int rows) {
        maxTitleRows = Math.max(1, rows);
    }

    public synchronized boolean scrollTitle(int delta, int width) {
        List<AttributedString> rows = allTitleRows(width);
        int maximum = Math.max(0, rows.size() - maxTitleRows);
        int next = Math.max(0, Math.min(maximum, titleOffset + delta));
        if (next == titleOffset) return false;
        titleOffset = next;
        return true;
    }

    public void setChatTitleSupplier(Supplier<String> supplier) {
        chatTitleSupplier = supplier == null ? () -> "" : supplier;
    }

    private synchronized List<AttributedString> allTitleRows(int width) {
        String title = chatTitleSupplier.get();
        if (title == null) title = "";
        if (!title.equals(lastTitle)) { lastTitle = title; titleOffset = 0; }
        if (title.isBlank()) return List.of();
        String safe = AnsiConstants.stripAnsi(title).replaceAll("[\\p{Cntrl}]", " ");
        return new AttributedString("Chat: " + safe).columnSplitLength(Math.max(1, width - 1));
    }

    private synchronized List<AttributedString> titleRows(int width) {
        List<AttributedString> rows = allTitleRows(width);
        titleOffset = Math.min(titleOffset, Math.max(0, rows.size() - maxTitleRows));
        if (rows.size() <= maxTitleRows) return rows;
        return rows.subList(titleOffset, titleOffset + maxTitleRows);
    }

    private boolean titleScrollable(int width) {
        return allTitleRows(width).size() > maxTitleRows;
    }

    /** The rows drawn at {@code width}: base rows, the lane row when shown, and the title rows. */
    public int getHeight(int width) {
        return heightWithoutActivityRow(width) + (activityRowShown ? 1 : 0);
    }

    /** The rows drawn at {@code width} if the lane row were dropped. */
    public int heightWithoutActivityRow(int width) {
        return BASE_ROWS + titleRows(width).size();
    }

    /** Whether the build/lane row is drawn (the layout drops it when the transcript needs the row). */
    public void setActivityRowShown(boolean shown) {
        this.activityRowShown = shown;
    }

    public boolean isActivityRowShown() {
        return activityRowShown;
    }

    /** The 1-based row the first chat-title row is drawn on. */
    public int firstTitleRow() {
        return BASE_ROWS + (activityRowShown ? 1 : 0);
    }

    private final Object drawLock;

    public TopBar(Object drawLock) {
        this.drawLock = drawLock;
    }

    // ── State setters ─────────────────────────────────────────────────────

    public void setAgentName(String agentName) {
        this.agentName = agentName != null ? agentName : "";
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId != null ? sessionId : "";
    }

    public void setMode(String mode) {
        this.mode = mode != null ? mode : "";
    }

    public void setPlanningMode(boolean planningMode) {
        this.planningMode = planningMode;
    }

    public void setEnforcerActive(boolean enforcerActive) {
        this.enforcerActive = enforcerActive;
    }

    public void setAlert(String alert) {
        this.alert = alert == null ? "" : alert.strip();
    }

    public String getAlert() {
        return alert;
    }

    /** Live token usage summary (from {@code ChatSessionMetrics#compactTokenSummary()}). */
    public void setTokenSummary(String summary) {
        this.tokenSummary = summary == null ? "" : summary.strip();
    }

    /** Last measured input / active model window, separate from cumulative usage. */
    public void setContextSummary(String summary) {
        this.contextSummary = summary == null ? "" : summary.strip();
    }

    /** Judge session summary (calls + tokens); shown next to the token summary. */
    public void setJudgeTokenSummary(String summary) {
        this.judgeTokenSummary = summary == null ? "" : summary.strip();
    }

    /**
     * Which agents are running builds or holding a build lane (the high-memory
     * activity lane or a named coordination lock), right-aligned on row 3.
     * Empty means idle: the row renders blank and keeps its space while it is shown.
     */
    public void setBuildActivitySummary(String summary) {
        this.buildActivitySummary = summary == null ? "" : summary.strip();
    }

    public void setTerminalWidth(int width) {
        this.terminalWidth = width > 0 ? width : 80;
    }

    // ── Rendering ─────────────────────────────────────────────────────────

    public void redraw() {
        synchronized (drawLock) {
            PrintStream out = System.out;
            out.print(SAVE_CURSOR);
            out.print(render(terminalWidth));
            out.print(RESTORE_CURSOR);
            out.flush();
        }
    }

    /**
     * Render all top-bar rows without moving or restoring the caller's cursor.
     * The TUI frame coordinator uses this form so the complete frame can be
     * emitted as one terminal write.
     */
    public String render(int width) {
        int w = Math.max(1, width > 0 ? width : 80);
        int drawWidth = Math.max(1, w - 1);
        StringBuilder frame = new StringBuilder();
        frame.append(ESC).append("1;1H").append(ESC).append("2K")
                .append(clipRow(buildContent(w), drawWidth));
        frame.append(ESC).append("2;1H").append(ESC).append("2K")
                .append(clipRow(buildAlert(w), drawWidth));
        if (activityRowShown) {
            frame.append(ESC).append("3;1H").append(ESC).append("2K")
                    .append(clipRow(buildActivityRow(w), drawWidth));
        }
        int row = firstTitleRow();
        for (AttributedString titleRow : titleRows(w)) {
            frame.append(ESC).append(row++).append(";1H").append(ESC).append("2K")
                    .append(BOLD).append(titleRow.toAnsi()).append(RESET);
        }
        frame.append(ESC).append(row).append(";1H").append(ESC).append("2K")
                .append(DIM).append(titleScrollable(w)
                        ? new AttributedString("↕ Scroll title with mouse wheel; /title shows full title")
                                .columnSubSequence(0, drawWidth).toString()
                        : HORIZONTAL_LINE.repeat(drawWidth))
                .append(RESET);
        return frame.toString();
    }

    private static String clipRow(String text, int columns) {
        AttributedString row = TerminalRowText.fromAnsi(text);
        return row.columnSubSequence(0, Math.min(columns, row.columnLength())).toAnsi();
    }

    private String buildContent(int width) {
        StringBuilder sb = new StringBuilder();

        // Logo
        sb.append(BOLD).append(CYAN).append(" kompile").append(RESET);

        // Agent
        if (!agentName.isEmpty()) {
            sb.append("  ").append(BOLD).append(WHITE).append("[")
                    .append(agentName).append("]").append(RESET);
        }

        // Session
        if (!sessionId.isEmpty()) {
            String shortSession = sessionId.length() > 16
                    ? sessionId.substring(0, 16) : sessionId;
            sb.append("  ").append(DIM).append("session: ")
                    .append(shortSession).append(RESET);
        }

        // Mode
        if (!mode.isEmpty()) {
            sb.append("  ").append(DIM).append(mode).append(RESET);
        }

        // Planning mode
        if (planningMode) {
            sb.append("  ").append(CYAN).append("[plan]").append(RESET);
        }

        // Judge
        if (enforcerActive) {
            sb.append("  ").append(MAGENTA).append("[judge]").append(RESET);
        }

        // Right-aligned help hint
        String leftVisible = AnsiConstants.stripAnsi(sb.toString());
        String hint = "Ctrl+G cancel  /help  /quit";
        int gap = width - leftVisible.length() - hint.length() - 1;
        if (gap > 2) {
            sb.append(" ".repeat(gap));
            sb.append(DIM).append(hint).append(RESET);
        }

        // Pad with inverse background
        String full = sb.toString();
        int visLen = AnsiConstants.visibleLength(full);
        int padding = Math.max(0, width - visLen);
        return INVERSE + full + " ".repeat(padding) + RESET;
    }

    private String buildAlert(int width) {
        if (alert.isBlank() && contextSummary.isBlank() && tokenSummary.isBlank() && judgeTokenSummary.isBlank()) {
            return " ".repeat(Math.max(1, width - 1));
        }
        if (!alert.isBlank()) {
            return renderAlert(alert, width);
        }
        // Idle row 2: live token usage + judge session, right-aligned to stay out
        // of the way of the logo/agent bar above.
        String summary = tokenSummary;
        String judge = judgeTokenSummary;
        String context = contextSummary;
        StringBuilder content = new StringBuilder();
        // Prioritize the window on narrow terminals; cumulative billing may be clipped.
        if (!context.isEmpty()) {
            content.append(DIM).append("context: ").append(RESET)
                   .append(CYAN).append(context).append(RESET);
        }
        if (!summary.isEmpty()) {
            if (content.length() > 0) content.append("   ");
            content.append(DIM).append("session tokens: ").append(RESET)
                   .append(CYAN).append(summary).append(RESET);
        }
        if (!judge.isEmpty()) {
            if (content.length() > 0) content.append("   ");
            content.append(MAGENTA).append("judge: ").append(RESET)
                   .append(DIM).append(judge).append(RESET);
        }
        if (content.length() == 0) {
            return " ".repeat(Math.max(1, width - 1));
        }
        int drawWidth = Math.max(1, width - 1);
        int visible = AnsiConstants.visibleLength(content.toString());
        if (visible > drawWidth) {
            // Long session/judge totals must not wrap into the transcript.
            String plain = AnsiConstants.stripAnsi(content.toString());
            return plain.substring(0, Math.max(0, drawWidth - 1)) + "…";
        }
        int lead = drawWidth - visible;
        return " ".repeat(lead) + content;
    }

    /**
     * Row 3, right-aligned under the session-token row: which agents are running
     * builds or holding a build lane. Count cells, not UTF-16 chars, and leave
     * the final column unused so the row never wraps into the transcript.
     */
    private String buildActivityRow(int width) {
        if (buildActivitySummary.isBlank()) {
            return " ".repeat(Math.max(1, width - 1));
        }
        int drawWidth = Math.max(1, width - 1);
        String singleLine = AnsiConstants.stripAnsi(buildActivitySummary)
                .replaceAll("[\\p{Cntrl}]", " ").replaceAll("\\s+", " ").strip();
        int available = Math.max(0, drawWidth - 3); // room for the " ⚒ " prefix
        AttributedString text = new AttributedString(singleLine);
        String body = text.columnLength() <= available ? singleLine
                : text.columnSubSequence(0, Math.max(0, available - 1)).toString() + "\u2026";
        String content = YELLOW + BOLD + " \u2692 " + RESET + YELLOW + body + RESET;
        int lead = Math.max(0, drawWidth - AnsiConstants.visibleLength(content));
        return " ".repeat(lead) + content;
    }

    private String renderAlert(String alertText, int width) {
        String singleLine = AnsiConstants.stripAnsi(alertText)
                .replaceAll("[\\p{Cntrl}]", " ").replaceAll("\\s+", " ").strip();
        // Diagnostics may contain wide Unicode or terminal controls. Count cells,
        // not UTF-16 chars, and leave the final column unused to prevent wrapping.
        int available = Math.max(0, width - 4);
        if (available == 0) return "";
        AttributedString text = new AttributedString(singleLine);
        String clipped = text.columnLength() <= available ? singleLine
                : text.columnSubSequence(0, Math.max(0, available - 1)).toString() + "\u2026";
        return YELLOW + BOLD + " \u26a0 " + RESET + YELLOW + clipped + RESET;
    }
}
