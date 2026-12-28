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

import ai.kompile.cli.main.chat.BackgroundTaskManager;
import ai.kompile.cli.main.chat.MessageQueue;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.render.ChatDisplayBlock;
import ai.kompile.cli.main.chat.config.ChatUiConfig;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.utils.AnsiConstants;
import org.jline.reader.LineReader;
import org.jline.reader.Widget;
import org.jline.terminal.Size;
import org.jline.terminal.Terminal;
import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStringBuilder;
import org.jline.utils.WCWidth;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

import static ai.kompile.utils.AnsiConstants.*;

/**
 * Unified TUI screen manager for kompile-chat.
 * Owns the full terminal layout: TopBar + scrollable content region + StatusBar.
 *
 * <pre>
 * ┌─────────────────────────────────────────────┐  Row 1   ← TopBar content
 * │ kompile  [claude]  session: cli-a1b2  [plan] │
 * │ ⚠ transient alert                            │  Row 2   ← fixed alert lane
 * ├─────────────────────────────────────────────┤  Row 3   ← TopBar separator
 * │                                              │
 * │  (managed transcript — agent output, tools,  │  Rows 4..N    ← transcript region
 * │   markdown, activity views, etc.)             │
 * ├─────────────────────────────────────────────┤  ← input separator
 * │ kompile &gt; user draft                         │  ← JLine-only input pane
 * │ Queue · 2 pending · ↑ edits latest            │  Fixed queue pane
 * │ → upcoming [a1b2c3d4] first pending message   │
 * ├─────────────────────────────────────────────┤  Row H-1 ← StatusBar separator
 * │ ⠋ proc-001 (2m) │ ◐ 1 bg │ Q:3 │ coder      │  Row H   ← StatusBar content
 * └─────────────────────────────────────────────┘
 * </pre>
 *
 * The transcript scroll region ends above a dedicated input pane. TopBar,
 * input, queue, activity, and StatusBar rows are never owned by transcript rendering.
 */
public class KompileTui {

    private static final String MAIN_CONTENT_VIEW = "main";
    private static final String REDRAW_WIDGET = "kompile-redraw-frame";
    private static final String REDRAW_WITH_INPUT_WIDGET = "kompile-redraw-frame-with-input";
    private static final Object COMMAND_OUTPUT_MONITOR = new Object();
    private static final InheritableThreadLocal<CommandOutputTransaction> ACTIVE_COMMAND_OUTPUT =
            new InheritableThreadLocal<>();
    private static final AtomicLong COMMAND_OUTPUT_SEQUENCE = new AtomicLong();
    private static final int MAX_MAIN_TRANSCRIPT_LINES = 2_000;
    private static final int MAX_TEMPORARY_COMMAND_OUTPUT_LINES = 20;
    private static final int MAX_COMMAND_PARTIAL_BYTES = 16 * 1024;
    private static final long MIN_ASYNC_FRAME_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    private static final long RESIZE_POLL_MILLIS = 500L;
    private static final String SCROLL_TO_BOTTOM_CONTROL = "[↓ Scroll to bottom]";
    private static final String SIDEBAR_LATEST_CONTROL = "[↓ Latest]";
    private static final Pattern WEB_LINK = Pattern.compile("https?://[^\\s\\p{Cntrl}<>\"│]+");

    private final TopBar topBar;
    private final StatusBar statusBar;
    private final TerminalRenderer renderer;
    private final MessageQueue messageQueue;

    /** Shared lock for all ANSI drawing to prevent interleaved output. */
    private final Object drawLock = new Object();
    private final ExecutorService redrawExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "kompile-tui-redraw");
        thread.setDaemon(true);
        return thread;
    });
    private final ScheduledExecutorService resizeExecutor =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "kompile-tui-resize");
                thread.setDaemon(true);
                return thread;
            });
    private static final String IMAGE_PREVIEW_VIEW = "__image_preview__";
    private final KittyImagePreview imageGraphics = new KittyImagePreview();
    private final ExecutorService imagePreviewExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "kompile-image-preview");
        thread.setDaemon(true);
        return thread;
    });
    private KittyImagePreview.Image previewImage;
    private long imagePreviewRequest;
    private final AtomicBoolean redrawQueued = new AtomicBoolean(false);
    private final AtomicBoolean redrawDirty = new AtomicBoolean(false);
    private final AtomicBoolean inputRedisplayRequested = new AtomicBoolean(false);
    private final AtomicLong alertVersion = new AtomicLong();
    private volatile long lastFrameNanos;

    private volatile Terminal terminal;
    private volatile int terminalHeight;
    private volatile int terminalWidth;
    // started is the retained surface lifetime; terminal attachment is independent.
    private volatile boolean started = false;
    private volatile boolean stopped;
    private volatile long attachmentVersion;
    // Shared only as a callback guard: a late named JLine widget lookup may now
    // resolve to another surface's widget on the same reader.
    private record RedrawAttachment(KompileTui owner, long version) {}
    private static final ThreadLocal<RedrawAttachment> REDRAW_ATTACHMENT = new ThreadLocal<>();
    // A redraw acquires this only AFTER JLine's reader lock. Detach never acquires
    // a reader lock, so it can wait for a frame without reversing JLine lock order.
    private final java.util.concurrent.locks.ReentrantReadWriteLock attachmentLock =
            new java.util.concurrent.locks.ReentrantReadWriteLock();
    private volatile LineReader lineReader;
    private volatile boolean inputPaneLayout;
    private volatile Widget clearInputWidget;
    private volatile Widget redisplayWidget;
    private volatile Object readerBinding;
    private record ReaderRedrawDispatch(LineReader reader, String frame, String input) {}
    private volatile ReaderRedrawDispatch readerRedrawDispatch;
    private Widget ownedRedrawWidget;
    private Widget ownedInputRedrawWidget;
    private Widget previousRedrawWidget;
    private Widget previousInputRedrawWidget;

    /**
     * Retained transcript entries let a running tool replace its own block while
     * output arrives, instead of appending a start row, raw deltas, and a duplicate
     * completion body. Unkeyed entries remain ordinary append-only transcript text.
     */
    private static final class TranscriptEntry {
        private final String key;
        private List<String> lines;
        // Presentation is replaceable; the transcript source survives /ui previews
        // and the independent, smaller inspector-card cache.
        private List<String> sourceLines;
        private boolean sourceTrimmed;
        private boolean typed;
        private String displayKind = "custom";
        private String displayTool = "";
        private String displaySummary = "";
        private boolean displayError;
        private Instant displayTimestamp;

        private TranscriptEntry(String key, List<String> lines) {
            this.key = key;
            this.lines = lines;
            this.sourceLines = lines;
        }
    }

    /** Character offsets within attributed text, with a complete native link target. */
    private record Hyperlink(int start, int end, String target) {}

    /** One wrapped terminal row independent of its logical line index, cached across redraws. */
    private record WrappedRow(AttributedString text, List<Hyperlink> links) {}

    /** One terminal row plus the retained logical line that produced it. */
    private record VisualRow(AttributedString text, int logicalLine, List<Hyperlink> links) {
        private VisualRow(AttributedString text, int logicalLine) {
            this(text, logicalLine, List.of());
        }
    }

    /** Absolute visual-row/cell coordinate within the active content view. */
    private record SelectionPoint(int row, int column) {}

    /** Normalized half-open selection range. */
    private record SelectionRange(SelectionPoint start, SelectionPoint end) {}

    /** Visible rows and their indexes in the complete visual transcript. */
    private record VisibleVisualRows(
            List<VisualRow> allRows,
            List<VisualRow> rows,
            List<Integer> absoluteIndexes) {}

    private final ChatSidebar sidebar;
    private volatile ChatUiConfig uiConfig = ChatUiConfig.classic();
    private boolean sidebarHidden;
    private boolean sidebarFocused;
    private static final String RESULTS_VIEW = "__results__";
    private static final String INSPECTOR_VIEW = "__result_inspector__";

    private final Deque<TranscriptEntry> mainTranscriptEntries = new ArrayDeque<>();
    private int mainTranscriptLineCount;
    private int mainTranscriptSourceLineCount;
    private volatile String contentViewKey = MAIN_CONTENT_VIEW;
    private volatile String contentViewTitle = "Main chat";
    private volatile List<String> contentViewLines = List.of();
    /** One immutable active-view layout, never a cache of previously visited transcripts. */
    private TranscriptLayout transcriptLayout;
    private long transcriptLayoutBuilds;
    private static final int MAX_WRAPPED_LINE_CACHE = 2_500;
    private int wrappedLineCacheWidth = -1;
    private final java.util.LinkedHashMap<String, List<WrappedRow>> wrappedLineCache =
            new java.util.LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, List<WrappedRow>> eldest) {
                    return size() > MAX_WRAPPED_LINE_CACHE;
                }
            };
    private record TranscriptLayout(List<String> source, int columns, boolean preserveHeader,
                                    boolean pinHeader, List<VisualRow> rows, int bodyRows) { }

    long transcriptLayoutBuildCountForTests() {
        synchronized (drawLock) { return transcriptLayoutBuilds; }
    }

    /** Rows from the transcript tail, or from the top for a temporary picker. */
    private volatile int contentScrollOffset = 0;
    /** Activity views pin their title row while their transcript body scrolls. */
    private volatile boolean contentViewPinsHeader = false;

    /**
     * Damage tracking for the content region: the exact rendered string painted
     * on each transcript screen row by the last frame. Unchanged rows are never
     * rewritten, so a frame whose transcript did not change emits no content
     * bytes at all — repeated erase/repass cycles are what made the transcript
     * flicker while many subagents streamed status updates. All fields are
     * only touched while holding {@code drawLock}.
     */
    private String[] paintedContentRows;
    private int paintedContentTop = Integer.MIN_VALUE;
    private int paintedContentBottom = Integer.MIN_VALUE;
    private boolean paintedSplit;
    private int paintedPreviewStamp;

    /** Optional project dashboard pinned between the top bar and transcript. */
    private volatile DashboardSnapshot dashboard = DashboardSnapshot.hidden();

    /** Browser-like transcript selection retained independently of viewport scroll. */
    private SelectionPoint selectionAnchorCell;
    private SelectionPoint selectionActiveCell;
    private boolean selectionDragging;
    private String selectionViewKey;
    private int selectionPointerX;
    private int selectionPointerY;
    /** An edge row stays selectable: drag scrolling waits until the pointer leaves the press row. */
    private boolean selectionEdgeScrollArmed;
    private boolean selectionAutoScrollScheduled;
    private long selectionVersion;

    /** True while a short-lived modal (for example the provider/model picker) owns the content area. */
    private volatile boolean temporaryWindowActive = false;
    /** Identity changes on every modal page transition, including returning to chat. */
    private record CommandOutputPage(boolean temporary) {}
    private volatile CommandOutputPage commandOutputPage = new CommandOutputPage(false);
    private volatile String temporaryWindowTitle = "";
    private volatile List<String> temporaryWindowLines = List.of();
    private final LinkedHashMap<String, String> temporaryCommandOutputBlocks =
            new LinkedHashMap<>();
    private String savedContentViewKey;
    private String savedContentViewTitle;
    private List<String> savedContentViewLines;
    private int savedContentScrollOffset;
    private boolean savedContentViewPinsHeader;

    /**
     * Extra rows reserved between the scroll region and the StatusBar.
     * Used by EmulatedPassthroughCommand for its input box, queue preview, etc.
     * ChatRepl leaves this at 0 (readline lives inside the scroll region).
     */
    private volatile int reservedMiddleRows = 0;
    private boolean resizeFramePending;

    /** Optional callback for recalculating reserved rows on resize. */
    private volatile ReservedRowsCalculator reservedRowsCalculator;
    private final List<Runnable> resizeListeners = new CopyOnWriteArrayList<>();

    // ── Construction ──────────────────────────────────────────────────────

    /**
     * Create a KompileTui with the given collaborators.
     * The StatusBar and TopBar are created internally with the shared drawLock.
     */
    public KompileTui(BackgroundTaskManager taskManager,
                      BackgroundProcessManager processManager,
                      MessageQueue messageQueue,
                      TerminalRenderer renderer) {
        this.renderer = renderer;
        this.sidebar = new ChatSidebar(renderer);
        this.messageQueue = messageQueue;
        this.topBar = new TopBar(drawLock);
        // StatusBar with externalScrollManagement=true — we own the scroll region
        this.statusBar = new StatusBar(
                taskManager, processManager, messageQueue, renderer,
                drawLock, true);
        this.statusBar.setRedrawRequester(this::requestRedraw);
        // Delivery can win just after a compact/tool-completion frame. Queue
        // invalidation must not depend on another activity tick or model delta.
        if (messageQueue != null) messageQueue.setChangeListener(this::requestRedraw);
    }

    // ── Accessors ─────────────────────────────────────────────────────────

    public TopBar getTopBar() {
        return topBar;
    }

    public StatusBar getStatusBar() {
        return statusBar;
    }

    public Object getDrawLock() {
        return drawLock;
    }

    public String getCurrentAlert() {
        return topBar.getAlert();
    }

    public boolean isStarted() {
        return started;
    }

    /** Replace the persistent project dashboard without appending transcript rows. */
    public void setDashboard(String title, List<String> lines) {
        String safeTitle = title == null || title.isBlank() ? "Dashboard" : title;
        List<String> safeLines = lines == null ? List.of() : lines.stream()
                .filter(java.util.Objects::nonNull)
                .limit(8)
                .toList();
        dashboard = new DashboardSnapshot(true, safeTitle, safeLines);
        if (started) requestRedrawWithInput();
    }

    /** Hide the project dashboard and release its pinned terminal rows. */
    public void clearDashboard() {
        dashboard = DashboardSnapshot.hidden();
        if (started) requestRedrawWithInput();
    }

    public DashboardSnapshot getDashboardSnapshot() {
        return dashboard;
    }

    public record DashboardSnapshot(boolean visible, String title, List<String> lines) {
        public DashboardSnapshot {
            title = title == null ? "Dashboard" : title;
            lines = lines == null ? List.of() : List.copyOf(lines);
        }

        private static DashboardSnapshot hidden() {
            return new DashboardSnapshot(false, "Dashboard", List.of());
        }
    }

    public static final long EPHEMERAL_MESSAGE_SECONDS = 10;

    /** Show a transient warning in the permanently reserved top alert row. */
    public void showAlert(String message) {
        if (message == null || message.isBlank()) return;
        showAlert(message, CompletableFuture.delayedExecutor(EPHEMERAL_MESSAGE_SECONDS, TimeUnit.SECONDS));
    }

    void showAlert(String message, java.util.concurrent.Executor expiryExecutor) {
        long version;
        synchronized (drawLock) {
            version = alertVersion.incrementAndGet();
            topBar.setAlert(message);
        }
        redrawAlert();
        expiryExecutor.execute(() -> {
            synchronized (drawLock) {
                if (!alertVersion.compareAndSet(version, version + 1)) return;
                topBar.setAlert("");
            }
            redrawAlert();
        });
    }

    public void clearAlert() {
        synchronized (drawLock) {
            alertVersion.incrementAndGet();
            topBar.setAlert("");
        }
        redrawAlert();
    }

    private void redrawAlert() {
        // Standard chat redraws under JLine's reader lock. Managed passthrough
        // owns its input and transcript itself: repaint only the header there,
        // without moving its editing cursor or replacing the agent's screen.
        synchronized (drawLock) {
            if (!started || terminal == null) return;
            if (lineReader != null) {
                requestRedraw();
            } else {
                if (!isCompactLayout()) writeTerminal(SAVE_CURSOR + topBar.render(terminalWidth) + RESTORE_CURSOR);
            }
        }
    }

    /** Small windows retain only the transcript and its input, not auxiliary chrome. */
    public boolean isCompactLayout() {
        int height = terminalHeight > 0 ? terminalHeight : 24;
        int width = terminalWidth > 0 ? terminalWidth : 80;
        return height < 16 || width < uiConfig.getMinChatColumns();
    }

    /** The rows each section gets at the current size, decided in one pass by {@link #layout()}. */
    record Layout(int top, int status, int queue, int reserved, int dashboard) { }

    /**
     * The row budget for the current terminal, in one pass. Sections that are always drawn come
     * first: the top bar's base and title rows, the status bar, the queue pane and the editor. The
     * transcript's floor ({@link #minimumTranscriptRows}) is held back from the rest, and the
     * optional sections share only what remains, in order: the top bar's lane row, the reserved
     * activity rows, then the dashboard. Every row position ({@link #scrollTop()},
     * {@link #scrollBottom()}, …) reads from this one result.
     */
    Layout layout() {
        if (isCompactLayout()) return new Layout(0, 0, 0, 0, 0);
        int height = terminalHeight > 0 ? terminalHeight : 24;
        int status = StatusBar.STATUS_HEIGHT;
        int queue = queueRowsForTerminal(terminalHeight);
        int editor = inputPaneLayout ? inputRowsForTerminal(height) + 1 : 1;
        int floor = minimumTranscriptRows(height);
        topBar.setMaxTitleRows(Math.max(1, Math.min(3, height / 16)));
        int top = topBar.heightWithoutActivityRow(terminalWidth);
        // A legacy managed terminal's reservation includes its own editor and is not negotiable.
        int legacyReserved = inputPaneLayout ? 0 : reservedMiddleRows;
        boolean laneRow = height - top - 1 - status - queue - editor - legacyReserved >= floor;
        topBar.setActivityRowShown(laneRow);
        if (laneRow) top++;
        int reserved;
        if (!inputPaneLayout) {
            reserved = reservedMiddleRows;
        } else {
            int available = Math.max(0, height - top - status - queue - editor - floor);
            // Dashboard and activity share the remaining space; neither can consume the
            // transcript's allocation. Retain a dashboard heading/body when it fits.
            int dashboardMinimum = dashboard.visible() && available >= 2 ? 2 : 0;
            reserved = Math.min(Math.min(reservedMiddleRows, height / 6), available - dashboardMinimum);
        }
        int dashboardRows = dashboard.visible()
                ? dashboardRowsForLayout(height, top, reserved + editor, queue, floor) : 0;
        return new Layout(top, status, queue, reserved, dashboardRows);
    }

    private int statusBarHeight() {
        return layout().status();
    }

    private int topBarHeight() {
        return layout().top();
    }

    /** Wheel over a long header scrolls its title, not the transcript. */
    public boolean scrollChatTitle(int delta, int mouseY) {
        // mouseY is 0-based: the title rows run from the first title row to just above the separator.
        if (mouseY < topBar.firstTitleRow() - 1 || mouseY >= topBarHeight() - 1) return false;
        topBar.scrollTitle(-delta, terminalWidth);
        requestRedraw();
        return true;
    }

    public int scrollTop() {
        Layout layout = layout();
        return layout.top() + layout.dashboard() + 1;
    }

    /** Stable responsive row budget; dashboard updates never resize the transcript. */
    public int getDashboardRegionRows() {
        return layout().dashboard();
    }

    /** The dashboard rows under a {@code topRows}-row top bar, keeping the transcript's floor. */
    static int dashboardRowsForLayout(int height, int topRows, int reservedRows, int queueRows) {
        return dashboardRowsForLayout(height, topRows, reservedRows, queueRows, minimumTranscriptRows(height));
    }

    private static int dashboardRowsForLayout(int height, int topRows, int reservedRows, int queueRows,
                                              int transcriptRows) {
        int desired = dashboardRowsForTerminal(height);
        int baseScrollTop = topRows + 1;
        int bottomWithoutDashboard = height - StatusBar.STATUS_HEIGHT
                - Math.max(0, reservedRows) - Math.max(0, queueRows);
        int availableScrollRows = Math.max(0, bottomWithoutDashboard - baseScrollTop + 1);
        int rows = Math.min(desired, Math.max(0, availableScrollRows - transcriptRows));
        return rows < 2 ? 0 : rows;
    }

    static int dashboardRowsForTerminal(int height) {
        if (height < 18) return 0;
        return Math.max(5, Math.min(9, height / 3));
    }

    /**
     * The last row of the central transcript/input allocation, immediately
     * before the fixed queue pane. When JLine is attached, {@link #inputTop()}
     * and {@link #transcriptBottom()} partition this allocation into disjoint
     * editor and transcript regions. Queue rows remain reserved while empty so
     * adding a message cannot move the live input pane.
     */
    public int scrollBottom() {
        if (terminalHeight <= 0) return scrollTop() + 2;
        Layout layout = layout();
        return Math.max(layout.top() + layout.dashboard() + 1,
                terminalHeight - layout.status() - layout.reserved() - layout.queue());
    }

    /**
     * Stable row budget owned exclusively by an attached JLine editor. The pane
     * grows on larger terminals but always leaves a separator and two transcript rows.
     * Terminal detach retains this budget; surfaces without an editor use one prompt row.
     */
    public int getInputRegionRows() {
        int desired = !inputPaneLayout
                ? 1 : inputRowsForTerminal(terminalHeight > 0 ? terminalHeight : 24);
        int maximum = Math.max(1, scrollBottom() - scrollTop() - 2);
        return Math.min(desired, maximum);
    }

    static int inputRowsForTerminal(int height) {
        if (height < 16) return 2;
        return Math.max(3, Math.min(8, height / 6));
    }

    /** First 1-based row owned by the JLine editor. */
    public int inputTop() {
        return Math.max(scrollTop(), scrollBottom() - getInputRegionRows() + 1);
    }

    /** Separator row between transcript and the JLine-owned pane. */
    public int inputSeparatorRow() {
        return isCompactLayout() ? inputTop() : Math.max(scrollTop(), inputTop() - 1);
    }

    /** Last 1-based row owned by transcript content. */
    public int transcriptBottom() {
        if (!inputPaneLayout) {
            return Math.max(scrollTop(), scrollBottom() - 1);
        }
        return Math.max(scrollTop(), inputSeparatorRow() - 1);
    }

    /** Number of fixed rows allocated to upcoming/queued messages. */
    public int getQueueRegionRows() {
        return layout().queue();
    }

    static int queueRowsForTerminal(int height) {
        if (height <= 0) return 0;
        if (height < 16) return 1;
        return Math.max(2, Math.min(5, height / 12 + 1));
    }

    public int queueTop() {
        return scrollBottom() + 1;
    }

    public int queueBottom() {
        return queueTop() + Math.max(0, getQueueRegionRows() - 1);
    }

    /** Snapshot of queue-pane text before cursor-addressed placement. */
    public List<String> getVisibleQueueLines() {
        synchronized (drawLock) {
            return visibleQueueLines();
        }
    }

    /**
     * Set extra rows reserved between the scroll region bottom and the StatusBar.
     * Call BEFORE {@link #start(Terminal)} or call {@link #reestablishScrollRegion()}
     * afterwards to re-apply.
     */
    public void setReservedMiddleRows(int rows) {
        this.reservedMiddleRows = Math.max(0, rows);
    }

    /**
     * Rows between the queue pane and the status bar. Legacy managed terminals include their own
     * editor in this reservation; the attached-editor layout fits it to the budget ({@link #layout()}).
     */
    public int getReservedMiddleRows() {
        return layout().reserved();
    }

    private static int minimumTranscriptRows(int height) {
        return Math.max(4, height / 3);
    }

    public void addResizeListener(Runnable listener) {
        if (listener != null) {
            resizeListeners.add(listener);
        }
    }

    /**
     * Install a calculator that recomputes reserved middle rows on every resize.
     * Also immediately computes and applies the value.
     */
    public void setReservedRowsCalculator(ReservedRowsCalculator calculator) {
        this.reservedRowsCalculator = calculator;
        recalcReservedMiddleRows(calculator);
    }

    /**
     * Recalculate reserved middle rows based on terminal height.
     */
    public void recalcReservedMiddleRows(ReservedRowsCalculator calculator) {
        if (calculator != null) {
            this.reservedMiddleRows = Math.max(0, calculator.calculate(terminalHeight, terminalWidth));
        }
    }

    /**
     * Callback interface for dynamically computing reserved middle rows
     * based on current terminal dimensions.
     */
    @FunctionalInterface
    public interface ReservedRowsCalculator {
        int calculate(int terminalHeight, int terminalWidth);
    }

    public int getTerminalWidth() {
        return terminalWidth;
    }

    public int getTerminalHeight() {
        return terminalHeight;
    }

    public boolean isMainContentView() {
        return MAIN_CONTENT_VIEW.equals(contentViewKey);
    }

    public String getContentViewKey() {
        return contentViewKey;
    }

    public String getContentViewTitle() {
        return contentViewTitle;
    }

    /** Snapshot used by focused renderer regressions and non-ANSI callers. */
    public List<String> getContentViewLines() {
        synchronized (drawLock) {
            return List.copyOf(contentViewLines);
        }
    }

    public int getContentScrollOffset() {
        return contentScrollOffset;
    }

    /** Whether the floating viewport shortcut should currently be shown. */
    public boolean isScrollToBottomControlVisible() {
        int width = terminalWidth > 0 ? terminalWidth : 80;
        return !temporaryWindowActive
                && contentScrollOffset > 0
                && width > AnsiConstants.visibleLength(SCROLL_TO_BOTTOM_CONTROL) + 2
                && scrollToBottomControlY() >= scrollTop() - 1;
    }

    /** Zero-based floating-control column, centered for the current terminal width. */
    public int scrollToBottomControlX() {
        int width = getChatColumns() + 1;
        int controlWidth = AnsiConstants.visibleLength(SCROLL_TO_BOTTOM_CONTROL);
        return Math.max(1, (width - controlWidth) / 2);
    }

    /** Zero-based row at the bottom of the transcript viewport. */
    public int scrollToBottomControlY() {
        return transcriptBottom() - 1;
    }

    /**
     * Handle a zero-based JLine primary-click coordinate. Only the visible
     * floating shortcut is active; every other click remains a no-op.
     */
    public boolean handleScrollToBottomClick(int x, int y) {
        int controlWidth = AnsiConstants.visibleLength(SCROLL_TO_BOTTOM_CONTROL);
        if (!isScrollToBottomControlVisible()
                || y != scrollToBottomControlY()
                || x < scrollToBottomControlX()
                || x >= scrollToBottomControlX() + controlWidth) {
            return false;
        }
        return scrollToBottom();
    }

    /** Begin a primary-button selection on a rendered transcript row. */
    public boolean beginTranscriptSelection(int x, int y) {
        synchronized (drawLock) {
            SelectionPoint point = selectionPointAt(x, y, false);
            if (point != null) sidebarFocused = false;
            if (point == null) {
                boolean changed = clearTranscriptSelectionLocked();
                if (changed) replaceScrollRegion(contentViewLines, contentViewPinsHeader);
                return changed;
            }
            selectionAnchorCell = point;
            selectionActiveCell = point;
            selectionDragging = true;
            selectionViewKey = contentViewKey;
            selectionPointerX = x;
            selectionPointerY = y;
            selectionEdgeScrollArmed = false;
            selectionAutoScrollScheduled = false;
            selectionVersion++;
            replaceScrollRegion(contentViewLines, contentViewPinsHeader);
            return true;
        }
    }

    /** Extend the active selection, scrolling when the pointer reaches a viewport edge. */
    public boolean dragTranscriptSelection(int x, int y) {
        synchronized (drawLock) {
            if (!selectionDragging || !selectionBelongsToActiveView()) return false;
            if (y != selectionPointerY) selectionEdgeScrollArmed = true;
            selectionPointerX = x;
            selectionPointerY = y;
            boolean changed = selectionEdgeScrollArmed && autoScrollSelectionAt(y);
            SelectionPoint point = selectionPointAt(x, y, true, true);
            if (point != null && !point.equals(selectionActiveCell)) {
                selectionActiveCell = point;
                changed = true;
            }
            scheduleSelectionAutoScrollLocked();
            if (changed) replaceScrollRegion(contentViewLines, contentViewPinsHeader);
            return changed;
        }
    }

    /** Finish a primary-button selection while retaining its highlight for copying. */
    public boolean finishTranscriptSelection(int x, int y) {
        synchronized (drawLock) {
            if (!selectionDragging || !selectionBelongsToActiveView()) return false;
            selectionPointerX = x;
            selectionPointerY = y;
            SelectionPoint point = selectionPointAt(x, y, true, true);
            if (point != null) selectionActiveCell = point;
            selectionDragging = false;
            if (selectionRangeLocked() == null) clearTranscriptSelectionLocked();
            replaceScrollRegion(contentViewLines, contentViewPinsHeader);
            return true;
        }
    }

    /** Clear any retained transcript selection. */
    public boolean clearTranscriptSelection() {
        synchronized (drawLock) {
            boolean changed = clearTranscriptSelectionLocked();
            if (changed) replaceScrollRegion(contentViewLines, contentViewPinsHeader);
            return changed;
        }
    }

    public boolean hasTranscriptSelection() {
        synchronized (drawLock) {
            return selectionRangeLocked() != null;
        }
    }

    /** Whether a zero-based terminal coordinate addresses a currently rendered transcript row. */
    public boolean isTranscriptCoordinate(int x, int y) {
        synchronized (drawLock) {
            return x >= 0 && selectionPointAt(x, y, false) != null;
        }
    }

    /** Plain selected text with ANSI removed and soft wraps joined back together. */
    public String getSelectedTranscriptText() {
        synchronized (drawLock) {
            List<VisualRow> rows = selectableVisualRows(contentViewLines, contentViewPinsHeader);
            SelectionRange range = selectionRangeLocked(rows);
            if (range == null) return "";
            StringBuilder selected = new StringBuilder();
            for (int rowIndex = range.start().row(); rowIndex <= range.end().row(); rowIndex++) {
                VisualRow row = rows.get(rowIndex);
                int from = rowIndex == range.start().row() ? range.start().column() : 0;
                int to = rowIndex == range.end().row()
                        ? range.end().column() : row.text().columnLength();
                if (to > from) {
                    selected.append(row.text().columnSubSequence(from, to));
                }
                if (rowIndex < range.end().row()
                        && row.logicalLine() != rows.get(rowIndex + 1).logicalLine()) {
                    selected.append('\n');
                }
            }
            return AnsiConstants.stripAnsi(selected.toString());
        }
    }

    /** Snapshot of the actual transcript rows selected by the current viewport. */
    public List<String> getVisibleContentLines() {
        synchronized (drawLock) {
            return visibleContentLines(contentViewLines, contentViewPinsHeader);
        }
    }

    public boolean isTemporaryWindowActive() {
        return temporaryWindowActive;
    }

    /**
     * Attach the active JLine reader. Redraw requests that arrive while a prompt
     * is live are dispatched through a JLine widget, so the reader lock serializes
     * them with printAbove/redisplay instead of letting ANSI frames interleave.
     */
    public void attachLineReader(LineReader reader) {
        attachmentLock.writeLock().lock();
        try {
            attachLineReaderLocked(reader);
        } finally {
            attachmentLock.writeLock().unlock();
        }
    }

    private void attachLineReaderLocked(LineReader reader) {
        if (stopped) throw new IllegalStateException("Chat surface is stopped");
        if (lineReader == reader) return;
        detachLineReader();
        this.lineReader = reader;
        inputPaneLayout = reader != null;
        if (reader instanceof InputPaneLineReader paneReader) {
            paneReader.setInputRows(this::getInputRegionRows);
            paneReader.setInputColumns(this::getInputColumns);
            paneReader.setBeforeViewportChange(() -> renderFrame(false, true));
            paneReader.setAfterRedisplay(() -> redrawSidebarAfterInput(reader));
            paneReader.setTranscriptOutput(this::recordInScrollRegion);
        }
        if (reader == null) return;
        Object binding = new Object();
        readerBinding = binding;
        this.clearInputWidget = reader.getWidgets().get(LineReader.CLEAR);
        this.redisplayWidget = reader.getWidgets().get(LineReader.REDISPLAY);
        ownedRedrawWidget = () -> redrawReaderFramePreservingInput(binding);
        ownedInputRedrawWidget = () -> redrawReaderFrameWithInput(binding);
        previousRedrawWidget = reader.getWidgets().put(REDRAW_WIDGET, ownedRedrawWidget);
        previousInputRedrawWidget = reader.getWidgets().put(
                REDRAW_WITH_INPUT_WIDGET, ownedInputRedrawWidget);
        // Async dispatch must never resolve a restored, unrelated widget after detach.
        // Keep the public aliases for existing callers, but give this binding private names.
        String suffix = ":" + java.util.UUID.randomUUID();
        ReaderRedrawDispatch dispatch = new ReaderRedrawDispatch(reader,
                REDRAW_WIDGET + suffix, REDRAW_WITH_INPUT_WIDGET + suffix);
        reader.getWidgets().put(dispatch.frame(), ownedRedrawWidget);
        reader.getWidgets().put(dispatch.input(), ownedInputRedrawWidget);
        readerRedrawDispatch = dispatch;
    }

    /**
     * Clear JLine's accepted echo from the whole input pane, including wrapped
     * and pasted rows. Call on the input thread after readLine returns and before
     * dispatching the line or starting another read. Never queue this cleanup:
     * an asynchronous clear could erase the next draft. JLine owns its buffer
     * and history; only the completed editor's terminal rows are cleared here.
     */
    public void clearSubmittedInput() {
        if (!started || lineReader == null) return;
        renderFrame(false, true);
    }

    /** Detach the reader before terminal shutdown. */
    public void detachLineReader() {
        attachmentLock.writeLock().lock();
        try {
            inputPaneLayout = false;
            detachLineReaderLocked();
        } finally {
            attachmentLock.writeLock().unlock();
        }
    }

    private void detachLineReaderLocked() {
        LineReader previous = lineReader;
        if (previous instanceof InputPaneLineReader paneReader) {
            paneReader.setInputRows(null);
            paneReader.setInputColumns(null);
            paneReader.setBeforeViewportChange(null);
            paneReader.setAfterRedisplay(null);
            paneReader.setTranscriptOutput(null);
        }
        ReaderRedrawDispatch dispatch = readerRedrawDispatch;
        readerRedrawDispatch = null;
        readerBinding = null;
        if (dispatch != null) {
            dispatch.reader().getWidgets().remove(dispatch.frame(), ownedRedrawWidget);
            dispatch.reader().getWidgets().remove(dispatch.input(), ownedInputRedrawWidget);
        }
        this.lineReader = null;
        this.clearInputWidget = null;
        this.redisplayWidget = null;
        if (previous != null) {
            restoreWidget(previous, REDRAW_WIDGET, ownedRedrawWidget, previousRedrawWidget);
            restoreWidget(previous, REDRAW_WITH_INPUT_WIDGET,
                    ownedInputRedrawWidget, previousInputRedrawWidget);
        }
        ownedRedrawWidget = null;
        ownedInputRedrawWidget = null;
        previousRedrawWidget = null;
        previousInputRedrawWidget = null;
    }

    private static void restoreWidget(LineReader reader, String name, Widget owned, Widget previous) {
        if (owned == null) return;
        if (previous == null) reader.getWidgets().remove(name, owned);
        else reader.getWidgets().replace(name, owned, previous);
    }

    /**
     * Repaint from inside an active JLine widget. Clearing JLine's cached display
     * before the cursor-addressed frame is essential: a plain REDISPLAY sees an
     * unchanged prompt, emits nothing, and leaves the physical cursor at column 1.
     */
    public boolean redrawForInputWidget() {
        if (!started || lineReader == null) return false;
        // This synchronous key-driven frame already includes every pending state
        // change, so a queued asynchronous frame may safely become a no-op.
        redrawDirty.set(false);
        inputRedisplayRequested.set(false);
        return redrawReaderFrameWithInput(readerBinding);
    }

    /**
     * Run one slash handler while routing its stdout/stderr into the retained
     * transcript. The transaction context is inherited by command-created worker
     * threads, while unrelated existing background producers retain their original
     * streams. This keeps legacy handler output out of JLine's small input pane.
     */
    public boolean runCommandOutput(BooleanSupplier command) {
        java.util.Objects.requireNonNull(command, "command");
        if (!started) return command.getAsBoolean();

        // System.out/System.err are process-wide. Serialize replacements across
        // TUI instances; Java monitors are reentrant for nested slash dispatches.
        synchronized (COMMAND_OUTPUT_MONITOR) {
            return runCommandOutputLocked(command);
        }
    }

    private boolean runCommandOutputLocked(BooleanSupplier command) {
        // readLine has returned, so the accepted command no longer belongs to
        // a live editor. Clear it before any handler output is emitted.
        renderFrame(false, true);

        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        CommandOutputTransaction previousTransaction = ACTIVE_COMMAND_OUTPUT.get();
        CommandOutputTransaction transaction = new CommandOutputTransaction(
                this, COMMAND_OUTPUT_SEQUENCE.incrementAndGet());
        CommandOutputStream output = new CommandOutputStream(transaction, originalOut);
        CommandOutputStream error = new CommandOutputStream(transaction, originalErr);
        PrintStream managedOut = commandPrintStream(output);
        PrintStream managedErr = commandPrintStream(error);
        boolean contextInstalled = false;
        boolean outInstalled = false;
        boolean errInstalled = false;
        Throwable commandFailure = null;
        try {
            ACTIVE_COMMAND_OUTPUT.set(transaction);
            contextInstalled = true;
            System.setOut(managedOut);
            outInstalled = true;
            System.setErr(managedErr);
            errInstalled = true;
            return command.getAsBoolean();
        } catch (RuntimeException | Error failure) {
            commandFailure = failure;
            throw failure;
        } finally {
            Throwable cleanupFailure = null;
            cleanupFailure = runCleanup(cleanupFailure, managedOut::flush);
            cleanupFailure = runCleanup(cleanupFailure, managedErr::flush);
            cleanupFailure = runCleanup(cleanupFailure, transaction::finish);
            if (outInstalled) {
                cleanupFailure = runCleanup(
                        cleanupFailure, () -> System.setOut(originalOut));
            }
            if (errInstalled) {
                cleanupFailure = runCleanup(
                        cleanupFailure, () -> System.setErr(originalErr));
            }
            if (contextInstalled) {
                cleanupFailure = runCleanup(cleanupFailure, () -> {
                    if (previousTransaction == null) {
                        ACTIVE_COMMAND_OUTPUT.remove();
                    } else {
                        ACTIVE_COMMAND_OUTPUT.set(previousTransaction);
                    }
                });
            }
            // Modal output belongs to the page, not to a (possibly nested) command.
            cleanupFailure = runCleanup(cleanupFailure, () -> renderFrame(false, true));
            if (cleanupFailure != null) {
                if (commandFailure != null) {
                    commandFailure.addSuppressed(cleanupFailure);
                } else if (cleanupFailure instanceof RuntimeException runtime) {
                    throw runtime;
                } else if (cleanupFailure instanceof Error errorFailure) {
                    throw errorFailure;
                } else {
                    throw new IllegalStateException(
                            "Could not restore command output", cleanupFailure);
                }
            }
        }
    }

    private static Throwable runCleanup(Throwable prior, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (RuntimeException | Error failure) {
            if (prior == null) return failure;
            prior.addSuppressed(failure);
        }
        return prior;
    }

    private PrintStream commandPrintStream(CommandOutputStream output) {
        return new PrintStream(
                output,
                true, StandardCharsets.UTF_8);
    }

    private static final class CommandOutputTransaction {
        private KompileTui tui;
        private final String keyPrefix;
        private long nextLine;
        private CommandOutputStream activeStream;
        private volatile boolean closed;

        private CommandOutputTransaction(KompileTui tui, long sequence) {
            this.tui = tui;
            this.keyPrefix = "command-output:" + sequence + ":";
        }

        private void activate(CommandOutputStream stream) {
            if (activeStream != null && activeStream != stream) {
                activeStream.finishPartialLocked();
            }
            activeStream = stream;
        }

        private String nextKey() {
            return keyPrefix + nextLine++;
        }

        private void finish() {
            synchronized (this) {
                try {
                    if (activeStream != null) activeStream.finishPartialLocked();
                } finally {
                    activeStream = null;
                    closed = true;
                    tui = null;
                }
            }
        }
    }

    private static final class CommandOutputStream extends OutputStream {
        private final CommandOutputTransaction transaction;
        private final PrintStream fallback;
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
        private String currentKey;
        private CommandOutputPage page;
        private boolean partialTruncated;
        private boolean afterCarriageReturn;

        private CommandOutputStream(
                CommandOutputTransaction transaction, PrintStream fallback) {
            this.transaction = transaction;
            this.fallback = fallback;
        }

        @Override
        public void write(int value) {
            if (!routesToTransaction()) {
                fallback.write(value);
                return;
            }
            synchronized (transaction) {
                if (transaction.closed) {
                    fallback.write(value);
                    return;
                }
                preparePageLocked();
                transaction.activate(this);
                appendByteLocked(value);
                if (value != '\n' && value != '\r') {
                    // Direct byte writers publish on flush/newline. Avoid decoding
                    // the complete growing buffer once per byte.
                    trimPendingLocked();
                }
            }
        }

        @Override
        public void write(byte[] bytes, int offset, int length) {
            if (!routesToTransaction()) {
                fallback.write(bytes, offset, length);
                return;
            }
            synchronized (transaction) {
                if (transaction.closed) {
                    fallback.write(bytes, offset, length);
                    return;
                }
                preparePageLocked();
                transaction.activate(this);
                int end = offset + length;
                for (int index = offset; index < end; index++) {
                    appendByteLocked(bytes[index] & 0xff);
                }
                if (pending.size() > 0) {
                    trimPendingLocked();
                    publishLocked(false);
                }
            }
        }

        @Override
        public void flush() {
            if (routesToTransaction()) {
                synchronized (transaction) {
                    if (!transaction.closed) {
                        preparePageLocked();
                        transaction.activate(this);
                        if (pending.size() > 0) publishLocked(false);
                    }
                }
            }
            fallback.flush();
        }

        private void preparePageLocked() {
            CommandOutputPage next = transaction.tui.commandOutputPage;
            if (page != next) {
                // Finish against the original destination. A dismissed modal rejects
                // this last flush rather than resurrecting its prompt in the next view.
                finishPartialLocked();
                page = next;
            }
        }

        private boolean routesToTransaction() {
            return ACTIVE_COMMAND_OUTPUT.get() == transaction && !transaction.closed;
        }

        private void appendByteLocked(int value) {
            if (value == '\r') {
                if (pending.size() > 0) {
                    trimPendingLocked();
                    publishLocked(false);
                }
                pending.reset();
                partialTruncated = false;
                afterCarriageReturn = true;
                return;
            }
            if (value == '\n') {
                if (pending.size() > 0) {
                    trimPendingLocked();
                    publishLocked(true);
                } else if (currentKey != null) {
                    currentKey = null;
                } else if (!afterCarriageReturn) {
                    ensureCurrentKeyLocked();
                    publishLocked(true);
                }
                afterCarriageReturn = false;
                partialTruncated = false;
                return;
            }

            ensureCurrentKeyLocked();
            pending.write(value);
            afterCarriageReturn = false;
        }

        private void trimPendingLocked() {
            if (pending.size() <= MAX_COMMAND_PARTIAL_BYTES) return;
            byte[] bytes = pending.toByteArray();
            // Retain half the cap so byte-at-a-time writers have substantial
            // headroom before another trim instead of copying on every byte.
            int start = bytes.length - (MAX_COMMAND_PARTIAL_BYTES / 2);
            while (start < bytes.length && (bytes[start] & 0xc0) == 0x80) start++;
            pending.reset();
            pending.write(bytes, start, bytes.length - start);
            partialTruncated = true;
        }

        private void ensureCurrentKeyLocked() {
            if (currentKey == null) currentKey = transaction.nextKey();
        }

        private void finishPartialLocked() {
            if (pending.size() > 0) publishLocked(false);
            pending.reset();
            currentKey = null;
            partialTruncated = false;
            afterCarriageReturn = false;
        }

        private void publishLocked(boolean complete) {
            byte[] bytes = pending.toByteArray();
            int length = bytes.length;
            KompileTui target = transaction.tui;
            if (target == null) return;
            String text = new String(bytes, 0, length, StandardCharsets.UTF_8);
            target.recordCommandOutputBlock(
                    page, currentKey, partialTruncated ? "…" + text : text);
            if (complete) {
                pending.reset();
                currentKey = null;
                partialTruncated = false;
                afterCarriageReturn = false;
            }
        }
    }

    private void recordCommandOutputBlock(CommandOutputPage page, String key, String text) {
        if (!page.temporary()) {
            upsertMainTranscriptBlock(key, text);
            return;
        }
        synchronized (drawLock) {
            if (page == commandOutputPage) {
                temporaryCommandOutputBlocks.put(key, text);
                while (temporaryCommandOutputBlocks.size()
                        > MAX_TEMPORARY_COMMAND_OUTPUT_LINES) {
                    var iterator = temporaryCommandOutputBlocks.keySet().iterator();
                    iterator.next();
                    iterator.remove();
                }
                contentViewLines = temporaryWindowDisplayLines();
                contentScrollOffset = clampScrollOffset(
                        contentScrollOffset, contentViewLines, contentViewPinsHeader);
            }
        }
        requestRedraw();
    }

    private boolean redrawReaderFrameWithInput(Object binding) {
        attachmentLock.readLock().lock();
        try {
            if (binding == null || binding != readerBinding || !isCurrentAttachment()) return false;
            return redrawAttachedReaderFrameWithInput();
        } finally {
            attachmentLock.readLock().unlock();
        }
    }

    private boolean redrawAttachedReaderFrameWithInput() {
        // Match LineReader.printAbove's ordering while replacing the whole frame:
        // remove the cached input, draw at absolute rows, then let JLine restore
        // both the prompt and its exact editing cursor.
        Widget clearInput = clearInputWidget;
        if (clearInput != null) {
            clearInput.apply();
        }
        // Resize/reflow can move transcript cells into the input pane. JLine's
        // CLEAR only knows its cached draft footprint, not those foreign cells.
        // Erase the entire pane under the reader lock before restoring the draft.
        renderFrame(false, true);
        Widget redisplay = redisplayWidget;
        boolean applied = redisplay == null || redisplay.apply();
        // A frame/status redraw can occur while JLine has the cursor hidden.
        writeTerminal(ESC + "?25h");
        return applied;
    }

    private boolean redrawReaderFramePreservingInput(Object binding) {
        attachmentLock.readLock().lock();
        try {
            if (binding == null || binding != readerBinding || !isCurrentAttachment()) return false;
            // Transcript frames never touch the dedicated input pane.
            renderFrame(true);
            return true;
        } finally {
            attachmentLock.readLock().unlock();
        }
    }

    private boolean isCurrentAttachment() {
        RedrawAttachment expected = REDRAW_ATTACHMENT.get();
        return started && terminal != null
                && (expected == null || (expected.owner() == this
                && expected.version() == attachmentVersion));
    }

    /** Coalesced redraw entry point used by status/activity listeners. */
    public void requestRedraw() {
        if (!started || terminal == null) return;
        redrawDirty.set(true);
        if (!redrawQueued.compareAndSet(false, true)) return;
        try {
            long version = attachmentVersion;
            redrawExecutor.execute(() -> runAsyncRedraw(version));
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            redrawQueued.set(false);
        }
    }

    /**
     * Recover the physical display without changing retained views or session state.
     * Use the resize recovery path so the full screen is erased and JLine restores
     * its draft and editing cursor under the reader lock.
     */
    public void requestFullRedraw() {
        if (!started || terminal == null) return;
        synchronized (drawLock) {
            resizeFramePending = true;
        }
        requestRedrawWithInput();
    }

    private void requestRedrawWithInput() {
        inputRedisplayRequested.set(true);
        requestRedraw();
    }

    private void runAsyncRedraw(long version) {
        REDRAW_ATTACHMENT.set(new RedrawAttachment(this, version));
        try {
            long remaining = MIN_ASYNC_FRAME_NANOS
                    - (System.nanoTime() - lastFrameNanos);
            if (remaining > 0L) LockSupport.parkNanos(remaining);
            boolean redisplayInput;
            ReaderRedrawDispatch dispatch;
            attachmentLock.readLock().lock();
            try {
                synchronized (drawLock) {
                    if (!isCurrentAttachment() || Thread.currentThread().isInterrupted()) return;
                    // Consume pending state only for this attachment, never its successor.
                    if (!redrawDirty.getAndSet(false)) return;
                    redisplayInput = inputRedisplayRequested.getAndSet(false);
                    dispatch = readerRedrawDispatch;
                }
            } finally {
                attachmentLock.readLock().unlock();
            }
            try {
                if (dispatch != null) {
                    try {
                        // callWidget acquires JLine's reader lock and checks its reading
                        // state atomically. A separate isReading() check races prompt
                        // startup/teardown and can strand a fresh prompt at column 1.
                        dispatch.reader().callWidget(redisplayInput
                                ? dispatch.input() : dispatch.frame());
                    } catch (IllegalStateException notReading) {
                        // Never clear after releasing JLine's reader lock: the next
                        // readLine may already be painting. Modal/command transitions
                        // perform their destructive clear synchronously between reads.
                        if (started) {
                            // Resize/reflow debris (foreign transcript cells inside the
                            // input pane) needs the erasing frame, not the cursor-
                            // preserving one; JLine is not reading, so its draft is
                            // already absent from the surface.
                            renderFrame(redisplayInput, true);
                        }
                    }
                } else if (started) {
                    renderFrame();
                }
            } catch (RuntimeException ignored) {
                // Prompt teardown can race a background diagnostic/status frame.
                if (started && lineReader == null) renderFrame();
            }
        } finally {
            REDRAW_ATTACHMENT.remove();
            redrawQueued.set(false);
            if (started && redrawDirty.get()) requestRedraw();
        }
    }

    /**
     * Replace the content region with a modal window while retaining the active
     * transcript/view underneath it. Background output continues to update the
     * retained transcript, but cannot overwrite this window until it closes.
     */
    public void showTemporaryWindow(String title, List<String> lines) {
        List<String> window = new ArrayList<>();
        window.add("╭─ " + (title == null || title.isBlank() ? "Kompile" : title)
                + " · PgUp/PgDn scroll ─╮");
        if (lines != null) {
            for (String line : lines) {
                window.add("│ " + (line == null ? "" : line) + " │");
            }
        }
        // Leave the terminal's final column unused, just like normal visual rows.
        window.add("╰" + "─".repeat(Math.max(1, Math.min(120, terminalWidth - 3))) + "╯");
        synchronized (drawLock) {
            clearTranscriptSelectionLocked();
            if (!temporaryWindowActive) {
                savedContentViewKey = contentViewKey;
                savedContentViewTitle = contentViewTitle;
                savedContentViewLines = contentViewLines;
                savedContentScrollOffset = contentScrollOffset;
                savedContentViewPinsHeader = contentViewPinsHeader;
            }
            // A new page replaces its predecessor, including command output
            // (OAuth instructions, prompts, errors). Ordinary frame redraws keep
            // this page's output; only an explicit page transition discards it.
            temporaryCommandOutputBlocks.clear();
            temporaryWindowActive = true;
            commandOutputPage = new CommandOutputPage(true);
            temporaryWindowTitle = title == null ? "" : title;
            temporaryWindowLines = List.copyOf(window);
            contentViewKey = "__temporary__";
            contentViewTitle = temporaryWindowTitle;
            contentViewLines = temporaryWindowDisplayLines();
            // A picker is a document, not a streaming transcript: always begin at
            // its first option and keep that position through background redraws.
            contentScrollOffset = 0;
            contentViewPinsHeader = true;
            // The previous JLine prompt belongs to the readLine call that just
            // finished. Clear its row before the picker owns the input anchor.
            replaceScrollRegion(contentViewLines, contentViewPinsHeader, true);
        }
        if (!started) {
            window.forEach(System.out::println);
        }
    }

    public void updateTemporaryWindow(String title, List<String> lines) {
        showTemporaryWindow(title, lines);
    }

    private List<String> temporaryWindowDisplayLines() {
        if (temporaryCommandOutputBlocks.isEmpty()) return temporaryWindowLines;
        List<String> display = new ArrayList<>(temporaryWindowLines);
        int insertion = Math.max(0, display.size() - 1);
        for (String output : temporaryCommandOutputBlocks.values()) {
            for (String line : splitLines(output)) {
                display.add(insertion++, "│ " + (line == null ? "" : line) + " │");
            }
        }
        return List.copyOf(display);
    }

    /** Close the modal and restore the exact view that was underneath it. */
    public void closeTemporaryWindow() {
        synchronized (drawLock) {
            if (!temporaryWindowActive) return;
            clearTranscriptSelectionLocked();
            temporaryWindowActive = false;
            commandOutputPage = new CommandOutputPage(false);
            contentViewKey = savedContentViewKey == null ? MAIN_CONTENT_VIEW : savedContentViewKey;
            contentViewTitle = savedContentViewTitle == null ? "Main chat" : savedContentViewTitle;
            if (MAIN_CONTENT_VIEW.equals(contentViewKey)) {
                contentViewLines = mainTranscriptSnapshot();
            } else {
                contentViewLines = savedContentViewLines == null ? List.of() : savedContentViewLines;
            }
            contentScrollOffset = savedContentScrollOffset;
            contentViewPinsHeader = savedContentViewPinsHeader;
            savedContentViewKey = null;
            savedContentViewTitle = null;
            savedContentViewLines = null;
            temporaryWindowLines = List.of();
            temporaryCommandOutputBlocks.clear();
            // Results/inspector pages are projections, not immutable snapshots:
            // settings and live card updates may have changed while the picker owned them.
            refreshResultsViewLocked();
            // The nested picker readLine has finished. Leave a clean cursor row
            // for the outer chat loop to render the normal "kompile> " prompt.
            replaceScrollRegion(contentViewLines, contentViewPinsHeader, true);
        }
    }

    /** Retain a JLine-owned user input row without printing it a second time. */
    public void rememberMainTranscriptLine(String text) {
        synchronized (drawLock) {
            rememberMainLines(splitLines(text));
        }
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────

    /**
     * Start the TUI: set scroll regions, draw top/bottom bars, start refresh threads.
     */
    public void start(Terminal terminal) {
        attachTerminal(terminal);
    }

    /**
     * Attach a terminal to this retained chat surface. Call on the input owner
     * between readLine calls, after attachLineReader when using JLine. Repeated
     * attachment to the same terminal is a no-op; moving requires detach first.
     * Does not take ownership of closing the supplied terminal.
     */
    public void attachTerminal(Terminal terminal) {
        java.util.Objects.requireNonNull(terminal, "terminal");
        attachmentLock.writeLock().lock();
        try {
            if (stopped) throw new IllegalStateException("Chat surface is stopped");
            if (this.terminal == terminal) return;
            if (this.terminal != null) {
                throw new IllegalStateException("Detach the current terminal first");
            }
            synchronized (drawLock) {
                attachTerminalLocked(terminal);
            }
        } finally {
            attachmentLock.writeLock().unlock();
        }
    }

    private void attachTerminalLocked(Terminal terminal) {
        if (!renderer.isAnsiEnabled()) return;
        boolean firstStart = !started;
        this.terminal = terminal;
        attachmentVersion++;
        updateTerminalSize(terminal.getSize());
        // Recalculate reserved rows now that we have real terminal dimensions
        recalcReservedMiddleRows(reservedRowsCalculator);

        started = true;
        topBar.setTerminalWidth(terminalWidth);

        // Establish the complete layout synchronously before readLine can paint
        // its first prompt. Leaving this to the queued status redraw races prompt
        // startup and can place "kompile>" on the cleared screen's home row.
        synchronized (drawLock) {
            writeTerminal(ESC + "2J" + ESC + "H"); // clear + home
            invalidatePaintedContentRows();
            statusBar.start(terminal);
            redrawDirty.set(false); // the frame below includes the initial status state
            renderFrame();
        }

        // Keep JLine's WINCH handler installed and independently observe the
        // terminal geometry. Some native-image and nested-terminal runtimes do
        // not deliver WINCH, but their Terminal size still changes.
        if (firstStart) {
            resizeExecutor.scheduleWithFixedDelay(
                    this::pollForTerminalResize,
                    RESIZE_POLL_MILLIS,
                    RESIZE_POLL_MILLIS,
                    TimeUnit.MILLISECONDS);
        }
    }

    /**
     * Release only the display, retaining transcript, activity view, viewport,
     * queue and background work. No terminal close or session shutdown occurs.
     * The caller must stop readLine before detaching and retain its reader/draft.
     * Static ChatCompleter routing is NOT switched by this surface-level method.
     */
    public void detachTerminal() {
        attachmentLock.writeLock().lock();
        try {
            synchronized (drawLock) {
                // A hidden surface cannot receive mouse release. Preserve the highlight,
                // but invalidate delayed drag callbacks so its viewport stays put.
                selectionDragging = false;
                selectionAutoScrollScheduled = false;
                selectionVersion++;
                if (terminal == null) {
                    detachLineReaderLocked();
                    return;
                }
                writeTerminal(imageGraphics.clear() + ESC + "r");
                invalidatePaintedContentRows();
                terminal = null;
                attachmentVersion++;
                // Keep the last input-pane geometry for detached viewport updates.
                detachLineReaderLocked();
                statusBar.detachTerminal();
            }
        } finally {
            attachmentLock.writeLock().unlock();
        }
    }

    public boolean isTerminalAttached() {
        return terminal != null;
    }

    /**
     * Refresh every layout layer after the terminal geometry changes.
     */
    public void handleResize() {
        Terminal active;
        long version;
        attachmentLock.readLock().lock();
        try {
            if (!started || terminal == null) return;
            active = terminal;
            version = attachmentVersion;
        } finally {
            attachmentLock.readLock().unlock();
        }
        // Terminal I/O may block. Do not prevent switching while sampling geometry.
        Size size = active.getSize();
        int sampledHeight = size.getRows() > 0 ? size.getRows() : 24;
        int sampledWidth = size.getColumns() > 0 ? size.getColumns() : 80;
        if (sampledHeight == terminalHeight && sampledWidth == terminalWidth) {
            return;
        }
        attachmentLock.writeLock().lock();
        try {
            if (!started || terminal != active || attachmentVersion != version) return;
            synchronized (drawLock) {
                if (!updateTerminalSize(size)) return;
                resizeFramePending = true;
                if (!activePaneLayout().split() && !RESULTS_VIEW.equals(contentViewKey)) sidebarFocused = false;
                topBar.setTerminalWidth(terminalWidth);
                recalcReservedMiddleRows(reservedRowsCalculator);
                statusBar.syncTerminalSize();
                requestRedrawWithInput();
            }
            fireResizeListeners();
        } finally {
            attachmentLock.writeLock().unlock();
        }
    }

    /**
     * Stop the TUI: reset scroll regions, clear bars, stop refresh threads.
     */
    public void stop() {
        attachmentLock.writeLock().lock();
        try {
            if (stopped) return;
            stopped = true;
            started = false;
            statusBar.stop();
            detachLineReader();
            resizeExecutor.shutdownNow();
            redrawExecutor.shutdownNow();
            synchronized (drawLock) {
                imagePreviewExecutor.shutdownNow();
                imagePreviewRequest++;
                previewImage = null;
                transcriptLayout = null;
                clearTranscriptSelectionLocked();
                // Only an attached surface may clear terminal rows on final close.
                if (terminal != null) {
                    terminal.writer().print(imageGraphics.clear() + ESC + "r" + ESC + "2J" + ESC + "H");
                    terminal.writer().flush();
                }
                invalidatePaintedContentRows();
                terminal = null;
                attachmentVersion++;
            }
        } finally {
            attachmentLock.writeLock().unlock();
        }
    }

    // ── Drawing ───────────────────────────────────────────────────────────

    /**
     * Redraw both bars without touching the content area.
     * Call after state changes that affect top or bottom bar.
     */
    public void redrawBars() {
        if (!started) return;
        requestRedraw();
    }

    /**
     * Repaint the active content view after an external renderer (such as JLine)
     * has redrawn the terminal. The view state remains authoritative in this
     * object, so redisplay cannot leave a stale or blank activity screen behind.
     */
    public void redrawContentView() {
        if (!started) return;
        synchronized (drawLock) {
            // JLine may have rewritten any row; never trust the paint cache here.
            invalidatePaintedContentRows();
            writeTerminal(scrollRegionSequence()
                    + renderContentRegion(contentViewLines, contentViewPinsHeader, false)
                    + renderScrollToBottomControl() + SAVE_CURSOR + renderSidebarRegion() + RESTORE_CURSOR);
        }
    }

    /**
     * Print text into the scroll region.
     * Moves cursor to the last scroll row, prints the text, then scrolls up.
     * Thread-safe via drawLock.
     */
    /**
     * Record streamed transcript lines without writing to the terminal.
     *
     * JLine owns the live input cursor while a prompt is active. Background
     * output uses {@code LineReader.printAbove} for the actual write; this
     * state-only hook keeps the TUI's authoritative transcript in sync without
     * moving the cursor from a non-JLine thread.
     */
    public void recordInScrollRegion(String text) {
        List<String> lines = splitLines(text);
        synchronized (drawLock) {
            int addedRows = visualRows(lines).size();
            rememberMainLines(lines);
            if (isMainContentView() && contentScrollOffset > 0) {
                contentScrollOffset = clampScrollOffset(
                        contentScrollOffset + addedRows, contentViewLines, false);
            }
        }
        // Managed output is rendered only by a complete cursor-addressed frame.
        // Never echo raw tool text into JLine's scroll region: one long logical
        // line can auto-wrap through the row reserved for the user's input.
        if (started) requestRedraw();
    }

    /**
     * Insert or replace one live tool/process block in the main transcript.
     * The block is retained while an activity view or modal is open and becomes
     * visible again when the user returns to the main chat.
     */
    public boolean upsertMainTranscriptBlock(String key, String text) {
        return upsertMainTranscriptBlock(key, text, null, true);
    }

    private boolean upsertMainTranscriptBlock(String key, String text, ChatDisplayBlock block, boolean allowInsert) {
        if (key == null || key.isBlank()) return false;
        List<String> lines = block != null ? displayLines(text) : splitLines(text);
        List<String> source = block == null ? lines : displayLines(block.classic().isEmpty()
                ? block.sections().stream().map(ChatDisplayBlock.Section::formattedContent)
                        .collect(java.util.stream.Collectors.joining("\n")) : block.classic());
        synchronized (drawLock) {
            List<String> previousContentLines = contentViewLines;
            int previousRows = 0;
            int rowsAfterBlock = 0;
            boolean preserveScrollback = isMainContentView() && contentScrollOffset > 0;
            TranscriptEntry matched = null;
            for (var entries = mainTranscriptEntries.descendingIterator(); entries.hasNext();) {
                TranscriptEntry entry = entries.next();
                if (key.equals(entry.key)) {
                    matched = entry;
                    if (preserveScrollback) previousRows = visualRows(entry.lines).size();
                    mainTranscriptLineCount -= entry.lines.size();
                    mainTranscriptSourceLineCount -= entry.sourceLines.size();
                    break;
                }
                if (preserveScrollback) rowsAfterBlock += visualRows(entry.lines).size();
            }
            if (matched == null) {
                // A retained sidebar card can outlive its transcript entry. Refresh
                // its inspector, but do not resurrect old activity at the live tail.
                if (!allowInsert) return started;
                rowsAfterBlock = 0; // New entries are appended at the live tail.
                matched = new TranscriptEntry(key, List.of());
                mainTranscriptEntries.addLast(matched);
            }
            matched.lines = List.copyOf(lines);
            matched.sourceLines = List.copyOf(source);
            matched.sourceTrimmed = false;
            matched.typed = block != null;
            if (block != null) {
                matched.displayKind = block.kind(); matched.displayTool = block.toolName();
                matched.displaySummary = block.summary(); matched.displayError = block.error();
                matched.displayTimestamp = block.timestamp();
            }
            mainTranscriptLineCount += matched.lines.size();
            mainTranscriptSourceLineCount += matched.sourceLines.size();
            trimMainTranscript();

            List<String> nextContentLines = isMainContentView() ? mainTranscriptSnapshot() : null;
            if (nextContentLines != null && !nextContentLines.equals(previousContentLines)) {
                contentViewLines = nextContentLines;
                if (!selectionStableAcross(
                        previousContentLines, false, contentViewLines, false)) {
                    clearTranscriptSelectionLocked();
                }
                if (preserveScrollback) {
                    int nextRows = visualRows(matched.lines).size();
                    // Offset is measured from the tail. Changes entirely above the
                    // viewport leave it alone; changes below it adjust for shrink
                    // as well as growth so already-visible messages stay in place.
                    boolean aboveViewport = rowsAfterBlock >= contentScrollOffset + transcriptCapacity();
                    contentScrollOffset = clampScrollOffset(
                            contentScrollOffset + (aboveViewport ? 0 : nextRows - previousRows),
                            contentViewLines, false);
                }
            }
        }
        requestRedraw();
        return started;
    }

    /** Resolve the left chat/editor column and the right results column. */
    public record PaneLayout(int chatColumns, int sidebarColumns) {
        public boolean split() { return sidebarColumns > 0; }
    }

    public static PaneLayout paneLayout(int terminalWidth, ChatUiConfig config) {
        int available = transcriptColumns(terminalWidth);
        if (config.getLayoutMode().equals("inline")) return new PaneLayout(available, 0);
        int side = Math.max(24, available * config.getSidebarWidthPercent() / 100);
        side = Math.min(side, available - config.getMinChatColumns() - 1);
        return side < 24 ? new PaneLayout(available, 0) : new PaneLayout(available - side - 1, side);
    }

    private PaneLayout activePaneLayout() {
        return isCompactLayout() || temporaryWindowActive || !isMainContentView() || sidebarHidden
                ? new PaneLayout(transcriptColumns(terminalWidth), 0) : paneLayout(terminalWidth, uiConfig);
    }

    public int getChatColumns() { return activePaneLayout().chatColumns(); }

    public int getInputColumns() {
        return activePaneLayout().split() ? getChatColumns() : (terminalWidth > 0 ? terminalWidth : 80);
    }

    /** Sidebar continues beside the editor and footer, down to the terminal bottom. */
    public int sidebarBottom() {
        // A third-party reader without our viewport adapter still owns full-width input.
        return lineReader != null && !(lineReader instanceof InputPaneLineReader)
                ? transcriptBottom() : (terminalHeight > 0 ? terminalHeight : 24);
    }

    private int sidebarCapacity() { return Math.max(1, sidebarBottom() - scrollTop() + 1); }
    private int footerWidth() { return activePaneLayout().split() ? getChatColumns() + 1 : terminalWidth; }

    private void redrawSidebarAfterInput(LineReader reader) {
        synchronized (drawLock) {
            if (!isCurrentAttachment() || lineReader != reader || !activePaneLayout().split()) return;
            writeTerminal(SAVE_CURSOR + renderSidebarRegion() + RESTORE_CURSOR);
        }
    }
    public boolean isSidebarVisible() { synchronized (drawLock) { return activePaneLayout().split(); } }
    public boolean isSidebarFocused() { synchronized (drawLock) { return sidebarFocused; } }
    /** Activity key of the sidebar's selected card; blank when nothing is selected. */
    public String sidebarSelectedKey() { synchronized (drawLock) { return sidebar.selectedKey(); } }
    public boolean isResultsView() { return RESULTS_VIEW.equals(contentViewKey) || INSPECTOR_VIEW.equals(contentViewKey); }
    public ChatUiConfig getUiConfig() { synchronized (drawLock) { return uiConfig.copy(); } }
    public List<String> getSidebarLines() {
        synchronized (drawLock) {
            return sidebar.render(uiConfig, Math.max(24, activePaneLayout().sidebarColumns()), sidebarCapacity());
        }
    }

    public void setUiConfig(ChatUiConfig config) {
        synchronized (drawLock) {
            uiConfig = config == null ? ChatUiConfig.classic() : config.copy();
            sidebar.trim(uiConfig);
            sidebarHidden = !uiConfig.isSidebarVisible();
            clearTranscriptSelectionLocked();
            mainTranscriptLineCount = 0;
            for (TranscriptEntry entry : mainTranscriptEntries) {
                if (entry.typed) {
                    ChatDisplayBlock block = sidebar.get(entry.key);
                    entry.lines = block != null && !entry.sourceTrimmed
                            ? displayLines(sidebar.inline(block, uiConfig)) : retainedInlineLines(entry);
                }
                mainTranscriptLineCount += entry.lines.size();
            }
            trimMainTranscript();
            if (isMainContentView()) contentViewLines = mainTranscriptSnapshot();
            refreshResultsViewLocked();
            if (!activePaneLayout().split() && !RESULTS_VIEW.equals(contentViewKey)) sidebarFocused = false;
            contentScrollOffset = clampScrollOffset(contentScrollOffset, contentViewLines, contentViewPinsHeader);
        }
        requestRedrawWithInput();
    }

    private List<String> retainedInlineLines(TranscriptEntry entry) {
        ChatUiConfig.Policy policy = uiConfig.policy(entry.displayError ? "error" : entry.displayKind, entry.displayTool);
        if (policy.inline().equals("none") && !entry.displayError) return List.of();
        if (policy.inline().equals("full")) {
            if (entry.displayTimestamp == null || entry.sourceLines.isEmpty()) return entry.sourceLines;
            return displayLines(renderer.attachMessageTimestamp(
                    entry.displayKind, String.join("\n", entry.sourceLines), entry.displayTimestamp, false));
        }
        String summaryText = entry.displaySummary.isBlank()
                ? entry.sourceLines.stream().filter(line -> !line.isBlank()).findFirst().orElse("")
                : entry.displaySummary;
        if (summaryText.isEmpty()) return List.of();
        return displayLines(renderer.attachMessageTimestamp(
                entry.displayKind, summaryText, entry.displayTimestamp, true));
    }

    private static List<String> displayLines(String text) { return text == null || text.isEmpty() ? List.of() : splitLines(text); }

    public boolean upsertDisplayBlock(ChatDisplayBlock block) {
        if (block == null || block.key().isBlank()) return false;
        ChatDisplayBlock existing;
        synchronized (drawLock) {
            existing = sidebar.get(block.key());
        }
        // Activity refreshes re-publish every process card on each tick even when
        // nothing changed; treating that as an upsert invalidated the sidebar row
        // cache, rebuilt the transcript entry, and stole the shared redraw frame
        // from output that actually has new content to show.
        if (block.equals(existing)) return started;
        synchronized (drawLock) {
            sidebar.upsert(block, uiConfig);
            if (block.kind().equals("custom") && block.summary().isBlank()
                    && block.classic().isBlank() && block.sections().isEmpty()) {
                mainTranscriptEntries.removeIf(entry -> {
                    if (block.key().equals(entry.key)) {
                        mainTranscriptLineCount -= entry.lines.size();
                        mainTranscriptSourceLineCount -= entry.sourceLines.size();
                        return true;
                    }
                    return false;
                });
                if (isMainContentView()) contentViewLines = mainTranscriptSnapshot();
            } else {
                // Card eviction is not a transcript deletion event.
                boolean explicitlyCleared = existing != null && existing.kind().equals("custom")
                        && existing.summary().isBlank() && existing.classic().isBlank() && existing.sections().isEmpty();
                upsertMainTranscriptBlock(block.key(), sidebar.inline(block, uiConfig), block,
                        existing == null || explicitlyCleared);
            }
            refreshResultsViewLocked();
        }
        if (started) requestRedraw();
        return started;
    }

    private void refreshResultsViewLocked() {
        if (temporaryWindowActive) return;
        if (RESULTS_VIEW.equals(contentViewKey)) {
            updateActivityView(RESULTS_VIEW, "Results", String.join("\n", sidebar.allRows(uiConfig, transcriptColumns(terminalWidth))));
        } else if (INSPECTOR_VIEW.equals(contentViewKey)) {
            updateActivityView(INSPECTOR_VIEW, "Result inspector", String.join("\n", sidebar.inspectorLines()));
        }
    }

    public void openResultsDrawer() {
        synchronized (drawLock) {
            sidebarFocused = true;
            showActivityView(RESULTS_VIEW, "Results · ↑/↓ selects · Enter inspects · /ui close", String.join("\n", sidebar.allRows(uiConfig, transcriptColumns(terminalWidth))));
            contentScrollOffset = clampScrollOffset(Integer.MAX_VALUE, contentViewLines, true);
            requestRedraw();
        }
    }

    public void openResultInspector() {
        synchronized (drawLock) {
            sidebarFocused = false;
            showActivityView(INSPECTOR_VIEW, "Result inspector · /ui close", String.join("\n", sidebar.inspectorLines()));
            contentScrollOffset = clampScrollOffset(Integer.MAX_VALUE, contentViewLines, true);
            requestRedraw();
        }
    }

    public void toggleSidebar() {
        synchronized (drawLock) {
            if (!paneLayout(terminalWidth, uiConfig).split()) { openResultsDrawer(); return; }
            sidebarHidden = !sidebarHidden;
            uiConfig.set("sidebar.visible", Boolean.toString(!sidebarHidden));
            sidebarFocused = false;
            clearTranscriptSelectionLocked();
        }
        requestRedrawWithInput();
    }

    public void toggleSidebarFocus() {
        synchronized (drawLock) {
            if (!activePaneLayout().split()) { openResultsDrawer(); return; }
            sidebarFocused = !sidebarFocused;
        }
        requestRedraw();
    }

    /** Inspection navigation is independent of activity follow-up routing. */
    public boolean navigateSidebar(int delta) {
        synchronized (drawLock) {
            if (!sidebarFocused) return false;
            if (!activePaneLayout().split() && !RESULTS_VIEW.equals(contentViewKey)) { sidebarFocused = false; return false; }
            selectResult(delta);
        }
        requestRedraw();
        return true;
    }
    public boolean expandSidebarSelection() {
        synchronized (drawLock) {
            if (!sidebarFocused) return false;
            if (!activePaneLayout().split() && !RESULTS_VIEW.equals(contentViewKey)) { sidebarFocused = false; return false; }
            if (RESULTS_VIEW.equals(contentViewKey)) { openResultInspector(); return true; }
            sidebar.toggleSelected(uiConfig);
        }
        requestRedraw();
        return true;
    }
    public void selectResult(int delta) {
        synchronized (drawLock) {
            sidebar.select(delta, uiConfig);
            refreshResultsViewLocked();
            if (RESULTS_VIEW.equals(contentViewKey)) {
                int target = sidebar.selectedRow(uiConfig, transcriptColumns(terminalWidth));
                int bodyRows = transcriptLayout(contentViewLines, true).bodyRows();
                contentScrollOffset = clampScrollOffset(bodyRows - target - Math.max(1, transcriptCapacity() - 1), contentViewLines, true);
            }
        }
        requestRedraw();
    }
    public void toggleResultSelection() { synchronized (drawLock) { sidebar.toggleSelected(uiConfig); refreshResultsViewLocked(); } requestRedraw(); }
    public void selectSidebarItem(String key) { synchronized (drawLock) { sidebar.selectKey(key); refreshResultsViewLocked(); } requestRedraw(); }
    public void toggleSidebarSection(String section) { synchronized (drawLock) { sidebar.toggleSection(section, uiConfig); refreshResultsViewLocked(); } requestRedraw(); }
    public void setSidebarFilter(String filter) { synchronized (drawLock) { sidebar.setFilter(filter); refreshResultsViewLocked(); } requestRedraw(); }
    public void pinSidebarSelection() { synchronized (drawLock) { sidebar.togglePin(); } requestRedraw(); }
    public void closeResultsView() { synchronized (drawLock) { sidebarFocused = false; } showMainView(); }

    public boolean isSidebarCoordinate(int x, int y) {
        synchronized (drawLock) {
            PaneLayout layout = activePaneLayout();
            return layout.split() && x > layout.chatColumns() && x < transcriptColumns(terminalWidth)
                    && y >= scrollTop() - 1 && y < sidebarBottom();
        }
    }
    public boolean scrollSidebarAt(int x, int y, int delta) {
        synchronized (drawLock) {
            if (!isSidebarCoordinate(x, y)) return false;
            sidebar.scroll(delta, uiConfig, activePaneLayout().sidebarColumns(), sidebarCapacity());
        }
        requestRedraw();
        return true;
    }
    /** The floating "latest" shortcut sits over the last sidebar row; checked before card clicks. */
    public boolean handleSidebarLatestClick(int x, int y) {
        synchronized (drawLock) {
            PaneLayout layout = activePaneLayout();
            if (!isSidebarLatestControlVisible()) return false;
            if (y != sidebarLatestControlY()
                    || x < sidebarLatestControlX(layout)
                    || x >= sidebarLatestControlX(layout) + AnsiConstants.visibleLength(SIDEBAR_LATEST_CONTROL)) return false;
            sidebar.jumpToLatest(uiConfig, layout.sidebarColumns(), sidebarCapacity());
        }
        requestRedraw();
        return true;
    }
    public boolean clickSidebarAt(int x, int y) {
        synchronized (drawLock) {
            if (!isSidebarCoordinate(x, y)) return false;
            sidebarFocused = true;
            sidebar.clickRow(y - scrollTop() + 1, uiConfig, activePaneLayout().sidebarColumns(), sidebarCapacity());
        }
        requestRedraw();
        return true;
    }

    public void printInScrollRegion(String text) {
        List<String> lines = splitLines(text);
        synchronized (drawLock) {
            rememberMainLines(lines);
        }
        if (!isMainContentView()) {
            // Parent chat output continues to be retained while a process view is
            // open, but must not bleed over the selected process transcript.
            return;
        }
        if (!started) {
            lines.forEach(System.out::println);
            return;
        }
        synchronized (drawLock) {
            if (contentScrollOffset > 0) {
                // Keep an explicitly scrolled viewport stable while new agent output
                // arrives. The user returns to the live tail with PageDown.
                contentScrollOffset = clampScrollOffset(
                        contentScrollOffset + visualRows(lines).size(), contentViewLines, false);
            }
        }
        requestRedraw();
    }

    /**
     * Display a temporary keyed status line (such as "Loading..." during session resume)
     * and paint it synchronously when the TUI is active so it appears immediately before
     * bulk loading work begins.
     */
    public void showTransientTranscriptStatus(String key, String text) {
        if (key == null || key.isBlank()) return;
        List<String> lines = splitLines(text);
        synchronized (drawLock) {
            List<String> previousContentLines = contentViewLines;
            upsertKeyedLinesLocked(key, lines);
            if (isMainContentView()) {
                contentViewLines = mainTranscriptSnapshot();
                if (!contentViewLines.equals(previousContentLines)
                        && !selectionStableAcross(previousContentLines, false, contentViewLines, false)) {
                    clearTranscriptSelectionLocked();
                }
                if (started && !temporaryWindowActive) {
                    redrawDirty.set(false);
                    renderFrame();
                }
            }
        }
    }

    /**
     * Atomically remove a keyed placeholder block and append a complete batch of
     * transcript lines in one snapshot and one synchronous frame paint.
     */
    public void replaceMainTranscriptBlockWithLines(String key, List<String> lines) {
        replaceMainTranscriptBlock(key, lines, true);
    }

    /** Remove a keyed placeholder block from the main transcript and repaint once. */
    public void removeMainTranscriptBlock(String key) {
        replaceMainTranscriptBlock(key, List.of(), true);
    }

    /**
     * Record a keyed status block into the retained main transcript without triggering
     * an async redraw (for callers that own their own synchronous terminal repaint).
     */
    public void recordMainTranscriptBlock(String key, List<String> lines) {
        if (key == null || key.isBlank()) return;
        List<String> flatLines = flattenLines(lines);
        synchronized (drawLock) {
            upsertKeyedLinesLocked(key, flatLines);
            if (isMainContentView()) {
                contentViewLines = mainTranscriptSnapshot();
            }
        }
    }

    /**
     * State-only batch replacement for callers that own their own synchronous terminal
     * repaint (such as managed passthrough resume replay).
     */
    public void replaceMainTranscriptBlockRecorded(String key, List<String> lines) {
        replaceMainTranscriptBlock(key, lines, false);
    }

    private void replaceMainTranscriptBlock(String key, List<String> lines, boolean renderNow) {
        List<String> flatLines = flattenLines(lines);
        boolean mainView;
        synchronized (drawLock) {
            List<String> previousContentLines = contentViewLines;
            boolean removed = removeKeyedEntryLocked(key);
            if (!flatLines.isEmpty()) {
                List<String> retained = List.copyOf(flatLines);
                mainTranscriptEntries.addLast(new TranscriptEntry(null, retained));
                mainTranscriptLineCount += retained.size();
                mainTranscriptSourceLineCount += retained.size();
                trimMainTranscript();
            }
            mainView = isMainContentView();
            if (mainView) {
                contentViewLines = mainTranscriptSnapshot();
                if (!contentViewLines.equals(previousContentLines)
                        && !selectionStableAcross(previousContentLines, false, contentViewLines, false)) {
                    clearTranscriptSelectionLocked();
                }
                if (contentScrollOffset > 0 && !flatLines.isEmpty()) {
                    contentScrollOffset = clampScrollOffset(
                            contentScrollOffset + visualRows(flatLines).size(), contentViewLines, false);
                } else if (contentScrollOffset > 0 && removed) {
                    contentScrollOffset = clampScrollOffset(contentScrollOffset, contentViewLines, false);
                }
            }
            if (renderNow && started && mainView && !temporaryWindowActive) {
                redrawDirty.set(false);
                renderFrame();
            }
        }
        if (renderNow && !started && mainView && !flatLines.isEmpty()) {
            flatLines.forEach(System.out::println);
        }
    }

    private void upsertKeyedLinesLocked(String key, List<String> lines) {
        List<String> retained = List.copyOf(lines);
        TranscriptEntry matched = null;
        for (var entries = mainTranscriptEntries.descendingIterator(); entries.hasNext();) {
            TranscriptEntry entry = entries.next();
            if (key.equals(entry.key)) {
                matched = entry;
                mainTranscriptLineCount -= entry.lines.size();
                mainTranscriptSourceLineCount -= entry.sourceLines.size();
                break;
            }
        }
        if (matched == null) {
            matched = new TranscriptEntry(key, List.of());
            mainTranscriptEntries.addLast(matched);
        }
        matched.lines = retained;
        matched.sourceLines = retained;
        matched.sourceTrimmed = false;
        matched.typed = false;
        mainTranscriptLineCount += retained.size();
        mainTranscriptSourceLineCount += retained.size();
        trimMainTranscript();
    }

    private boolean removeKeyedEntryLocked(String key) {
        if (key == null || key.isBlank()) return false;
        boolean removed = false;
        var it = mainTranscriptEntries.iterator();
        while (it.hasNext()) {
            TranscriptEntry entry = it.next();
            if (key.equals(entry.key)) {
                mainTranscriptLineCount -= entry.lines.size();
                mainTranscriptSourceLineCount -= entry.sourceLines.size();
                it.remove();
                removed = true;
            }
        }
        return removed;
    }

    private static List<String> flattenLines(List<String> lines) {
        if (lines == null || lines.isEmpty()) return List.of();
        List<String> flat = new ArrayList<>(lines.size());
        for (String line : lines) {
            flat.addAll(splitLines(line));
        }
        return flat;
    }

    public boolean isImagePreviewView() {
        return IMAGE_PREVIEW_VIEW.equals(contentViewKey);
    }

    /** The selected preview can be temporarily covered by a picker. Called under drawLock. */
    private boolean hasImagePreviewSelection() {
        return isImagePreviewView() || (temporaryWindowActive && IMAGE_PREVIEW_VIEW.equals(savedContentViewKey));
    }

    /** Preview a trusted local attachment without putting graphics escapes in retained text. */
    public boolean previewImage(java.nio.file.Path path) {
        synchronized (drawLock) {
            if (stopped || !started || temporaryWindowActive || path == null
                    || !KittyImagePreview.eligible(terminal, uiConfig.getImageProtocol())) return false;
            long request = ++imagePreviewRequest;
            Terminal previewTerminal = terminal;
            String protocol = uiConfig.getImageProtocol();
            previewImage = null;
            showActivityView(IMAGE_PREVIEW_VIEW, "Image preview · /ui close", "");
            imagePreviewExecutor.execute(() -> {
                synchronized (drawLock) {
                    if (stopped || request != imagePreviewRequest || !hasImagePreviewSelection()) return;
                }
                try {
                    if (!KittyImagePreview.supported(previewTerminal, protocol)) {
                        throw new java.io.IOException("terminal graphics capabilities are unavailable");
                    }
                    synchronized (drawLock) {
                        if (stopped || request != imagePreviewRequest || !hasImagePreviewSelection()) return;
                    }
                    KittyImagePreview.Image prepared = KittyImagePreview.read(path);
                    synchronized (drawLock) {
                        if (stopped || request != imagePreviewRequest || !hasImagePreviewSelection()) return;
                        previewImage = prepared;
                        String title = "Image preview · " + prepared.name() + " · /ui close";
                        if (temporaryWindowActive) {
                            savedContentViewTitle = title;
                            savedContentViewLines = List.of("── " + title + " ──");
                        } else {
                            updateActivityView(IMAGE_PREVIEW_VIEW, title, "");
                        }
                        requestRedraw();
                    }
                } catch (java.io.IOException | RuntimeException | LinkageError unavailable) {
                    synchronized (drawLock) {
                        if (stopped || request != imagePreviewRequest || !hasImagePreviewSelection()) return;
                        if (temporaryWindowActive) {
                            savedContentViewKey = MAIN_CONTENT_VIEW;
                            savedContentViewTitle = "Main chat";
                            savedContentViewLines = null;
                            savedContentViewPinsHeader = false;
                            savedContentScrollOffset = 0;
                            imagePreviewRequest++;
                        } else {
                            showMainViewIf(this::isImagePreviewView);
                        }
                        showAlert("Image still attached; preview unavailable: " + unavailable.getMessage());
                    }
                }
            });
            return true;
        }
    }

    /**
     * Replace the transcript area with one process/subagent/task view. The
     * replacement is cursor-addressed rather than newline-driven, so live input
     * and the activity tree below it do not drift down the terminal.
     */
    public void showActivityView(String key, String title, String content) {
        if (temporaryWindowActive) return;
        List<String> lines = new ArrayList<>();
        lines.add("── " + (title == null || title.isBlank() ? "Activity" : title) + " ──");
        lines.addAll(splitLines(content));
        boolean plainOutput = !started;
        synchronized (drawLock) {
            if (temporaryWindowActive) return;
            boolean wasSplit = activePaneLayout().split();
            clearTranscriptSelectionLocked();
            if (!IMAGE_PREVIEW_VIEW.equals(key)) {
                imagePreviewRequest++;
                previewImage = null;
            }
            contentViewKey = key == null || key.isBlank() ? "activity" : key;
            contentViewTitle = title == null || title.isBlank() ? "Activity" : title;
            contentViewLines = List.copyOf(lines);
            contentScrollOffset = 0;
            contentViewPinsHeader = true;
            replaceScrollRegion(lines, true);
            if (wasSplit != activePaneLayout().split()) requestRedrawWithInput();
        }
        if (plainOutput) {
            lines.forEach(System.out::println);
        }
    }

    /**
     * Refresh the currently selected activity without snapping a reader back to
     * the tail. Updates for any other key are stale and are ignored; explicit
     * navigation switches views through {@link #showActivityView}.
     */
    public void updateActivityView(String key, String title, String content) {
        if (key == null || key.isBlank()) return;
        String normalizedTitle = title == null || title.isBlank() ? "Activity" : title;
        List<String> lines = new ArrayList<>();
        lines.add("── " + normalizedTitle + " ──");
        lines.addAll(splitLines(content));
        synchronized (drawLock) {
            if (temporaryWindowActive || !key.equals(contentViewKey)) return;
            // The activity refresh runs on every captured output line; when the
            // rendered frame is byte-identical, repainting the whole scroll region
            // again would only bury the next real transcript line.
            if (lines.equals(contentViewLines) && normalizedTitle.equals(contentViewTitle)) return;
            if (!selectionStableAcross(contentViewLines, true, lines, true)) {
                clearTranscriptSelectionLocked();
            }
            int previousSize = transcriptLayout(contentViewLines, true).bodyRows();
            boolean followingTail = contentScrollOffset == 0;
            contentViewTitle = normalizedTitle;
            contentViewLines = List.copyOf(lines);
            contentViewPinsHeader = true;
            int nextSize = transcriptLayout(contentViewLines, true).bodyRows();
            if (!followingTail && nextSize > previousSize) {
                contentScrollOffset += nextSize - previousSize;
            }
            contentScrollOffset = clampScrollOffset(
                    followingTail ? 0 : contentScrollOffset, contentViewLines, true);
            replaceScrollRegion(contentViewLines, true);
        }
    }

    /** Restore the retained parent-chat transcript in-place. */
    public void showMainView() {
        showMainViewIf(() -> true);
    }

    /**
     * Restore Main only if the caller's selection is still current. The guard is
     * evaluated under the draw lock so a delayed refresh cannot overwrite newer
     * explicit navigation in either direction.
     */
    public void showMainViewIf(BooleanSupplier stillSelected) {
        synchronized (drawLock) {
            // Opening a picker and a delayed activity refresh compete for this
            // same lock. An ownership check before acquiring it is not sufficient.
            if (temporaryWindowActive) return;
            if (stillSelected != null && !stillSelected.getAsBoolean()) return;
            imagePreviewRequest++;
            previewImage = null;
            clearTranscriptSelectionLocked();
            boolean wasSplit = activePaneLayout().split();
            contentViewKey = MAIN_CONTENT_VIEW;
            contentViewTitle = "Main chat";
            List<String> lines = mainTranscriptSnapshot();
            contentViewLines = List.copyOf(lines);
            contentScrollOffset = 0;
            contentViewPinsHeader = false;
            replaceScrollRegion(lines, false);
            if (wasSplit != activePaneLayout().split()) requestRedrawWithInput();
        }
    }

    /** Scroll upward for positive deltas and downward for negative deltas. */
    public boolean scrollContent(int deltaLines) {
        if (deltaLines == 0) return false;
        synchronized (drawLock) {
            int next = clampScrollOffset(
                    contentScrollOffset + (temporaryWindowActive ? -deltaLines : deltaLines),
                    contentViewLines, contentViewPinsHeader);
            if (next == contentScrollOffset) return false;
            contentScrollOffset = next;
            replaceScrollRegion(contentViewLines, contentViewPinsHeader);
            return true;
        }
    }

    public boolean pageContent(int direction) {
        int page = Math.max(1, transcriptCapacity() - 2);
        return scrollContent(direction > 0 ? page : -page);
    }

    public boolean scrollToTop() {
        synchronized (drawLock) {
            int top = temporaryWindowActive ? 0
                    : clampScrollOffset(Integer.MAX_VALUE, contentViewLines, contentViewPinsHeader);
            if (contentScrollOffset == top) return false;
            contentScrollOffset = top;
            replaceScrollRegion(contentViewLines, contentViewPinsHeader);
            return true;
        }
    }

    public boolean scrollToBottom() {
        synchronized (drawLock) {
            int bottom = temporaryWindowActive
                    ? clampScrollOffset(Integer.MAX_VALUE, contentViewLines, contentViewPinsHeader) : 0;
            if (contentScrollOffset == bottom) return false;
            contentScrollOffset = bottom;
            replaceScrollRegion(contentViewLines, contentViewPinsHeader);
            return true;
        }
    }

    private void rememberMainLines(List<String> lines) {
        List<String> retained = List.copyOf(lines);
        mainTranscriptEntries.addLast(new TranscriptEntry(null, retained));
        mainTranscriptLineCount += retained.size();
        mainTranscriptSourceLineCount += retained.size();
        trimMainTranscript();
        if (isMainContentView()) {
            contentViewLines = mainTranscriptSnapshot();
        }
    }

    private void trimMainTranscript() {
        boolean trimmed = false;
        while ((mainTranscriptLineCount > MAX_MAIN_TRANSCRIPT_LINES
                || mainTranscriptEntries.size() > MAX_MAIN_TRANSCRIPT_LINES)
                && !mainTranscriptEntries.isEmpty()) {
            trimmed = true;
            TranscriptEntry first = mainTranscriptEntries.peekFirst();
            int overflow = Math.max(1, mainTranscriptLineCount - MAX_MAIN_TRANSCRIPT_LINES);
            if (first.lines.size() <= overflow) {
                mainTranscriptEntries.removeFirst();
                mainTranscriptLineCount -= first.lines.size();
                mainTranscriptSourceLineCount -= first.sourceLines.size();
            } else {
                mainTranscriptLineCount -= first.lines.size();
                first.lines = List.copyOf(first.lines.subList(overflow, first.lines.size()));
                int sourceOverflow = Math.min(overflow, first.sourceLines.size());
                first.sourceLines = List.copyOf(first.sourceLines.subList(sourceOverflow, first.sourceLines.size()));
                first.sourceTrimmed = true;
                mainTranscriptSourceLineCount -= sourceOverflow;
                mainTranscriptLineCount += first.lines.size();
            }
        }
        // Inspector/source retention is a separate budget. Hidden output from
        // long-running children must not evict visible chat or reorder live cards.
        for (TranscriptEntry entry : mainTranscriptEntries) {
            int overflow = mainTranscriptSourceLineCount - MAX_MAIN_TRANSCRIPT_LINES;
            if (overflow <= 0) break;
            // Keep source backing the retained display. Otherwise even a
            // layout-only /ui change would reproject visible assistant text
            // from an empty source and erase it. Only hidden excess is trimmed.
            int removable = Math.max(0, entry.sourceLines.size() - entry.lines.size());
            int removed = Math.min(overflow, removable);
            if (removed == 0) continue;
            entry.sourceLines = List.copyOf(entry.sourceLines.subList(removed, entry.sourceLines.size()));
            entry.sourceTrimmed = true;
            mainTranscriptSourceLineCount -= removed;
        }
        if (trimmed && selectionBelongsToActiveView()) clearTranscriptSelectionLocked();
    }

    private List<String> mainTranscriptSnapshot() {
        List<String> lines = new ArrayList<>(mainTranscriptLineCount);
        for (TranscriptEntry entry : mainTranscriptEntries) {
            lines.addAll(entry.lines);
        }
        return List.copyOf(lines);
    }

    private static List<String> splitLines(String text) {
        if (text == null) {
            return List.of("");
        }
        return List.of(text.split("\\R", -1));
    }

    private void writeScrollLine(String line) {
        int bottom = transcriptScrollRegionBottom();
        writeTerminal(ESC + scrollTop() + ";" + bottom + "r"
                + ESC + bottom + ";1H" + ESC + "2K" + line + '\n'
                + (lineReader == null
                        ? ESC + inputAnchorRow() + ";1H"
                        : activeInputRegionSequence()));
    }

    /** Emit one complete cursor-addressed frame through the process terminal stream. */
    private void renderFrame() {
        renderFrame(false, false);
    }

    private void renderFrame(boolean preserveInputCursor) {
        renderFrame(preserveInputCursor, false);
    }

    private void renderFrame(boolean preserveInputCursor, boolean clearInputRows) {
        if (!started) return;
        synchronized (drawLock) {
            if (!isCurrentAttachment()) return;
            StringBuilder frame = new StringBuilder();
            if (preserveInputCursor) {
                frame.append('\033').append('7').append(ESC).append("?25l");
            }
            if (resizeFramePending && (!preserveInputCursor || clearInputRows)) {
                // Reflow or explicit display recovery can leave debris anywhere on screen.
                frame.append(imageGraphics.clear()).append(ESC).append('r').append(ESC).append("2J");
                invalidatePaintedContentRows();
                resizeFramePending = false;
            }
            frame.append(scrollRegionSequence());
            if (!isCompactLayout()) frame.append(topBar.render(terminalWidth));
            frame.append(renderDashboardRegion());
            frame.append(renderContentRegion(
                    contentViewLines, contentViewPinsHeader, clearInputRows));
            frame.append(renderScrollToBottomControl());
            frame.append(renderInputSeparator());
            frame.append(renderQueueRegion());
            if (!isCompactLayout()) frame.append(statusBar.render(terminalHeight, footerWidth(), getReservedMiddleRows()));
            frame.append(renderSidebarRegion());
            frame.append(ESC).append(inputAnchorRow()).append(";1H");
            if (preserveInputCursor) {
                frame.append('\033').append('8').append(ESC).append("?25h");
            } else if (clearInputRows) {
                frame.append(ESC).append("?25h");
            }
            writeTerminal(frame.toString());
            lastFrameNanos = System.nanoTime();
        }
    }

    private String scrollRegionSequence() {
        if (lineReader != null) return activeInputRegionSequence();
        int top = scrollTop();
        int bottom = scrollBottom();
        if (bottom <= top + 2) return "";
        return ESC + top + ";" + bottom + "r" + ESC + bottom + ";1H";
    }

    /** Keep all JLine line insertion/deletion and overflow inside its own pane. */
    private String activeInputRegionSequence() {
        int top = inputTop();
        int bottom = scrollBottom();
        if (bottom <= top) return ESC + top + ";1H";
        return ESC + top + ";" + bottom + "r" + ESC + top + ";1H";
    }

    private int transcriptScrollRegionBottom() {
        return lineReader == null ? scrollBottom() : transcriptBottom();
    }

    private int inputAnchorRow() {
        return lineReader == null ? scrollBottom() : inputTop();
    }

    private String renderInputSeparator() {
        if (isCompactLayout() || lineReader == null || inputSeparatorRow() >= inputTop()) return "";
        int width = Math.max(1, footerWidth() - 1);
        return ESC + inputSeparatorRow() + ";1H" + ESC + "2K"
                + DIM + "─".repeat(width) + RESET;
    }

    /** Paint the dashboard into rows permanently excluded from the transcript. */
    private String renderDashboardRegion() {
        DashboardSnapshot snapshot = dashboard;
        int rows = getDashboardRegionRows();
        if (!snapshot.visible() || rows <= 0) return "";

        int width = Math.max(8, terminalWidth > 0 ? terminalWidth : 80);
        int top = topBarHeight() + 1;
        StringBuilder frame = new StringBuilder();
        for (int row = top; row < top + rows; row++) {
            frame.append(ESC).append(row).append(";1H").append(ESC).append("2K");
        }

        String heading = "  " + snapshot.title();
        frame.append(ESC).append(top).append(";1H")
                .append(BOLD).append(CYAN).append(INVERSE)
                .append(truncateDashboardLine(heading, width - 1))
                .append(RESET);
        int contentRows = rows - 1;
        List<String> visibleLines = dashboardContentLines(snapshot.lines(), contentRows);
        for (int index = 0; index < visibleLines.size() && index < contentRows; index++) {
            String line = "  " + visibleLines.get(index);
            frame.append(ESC).append(top + index + 1).append(";1H")
                    .append(truncateDashboardLine(line, width - 1));
        }
        return frame.toString();
    }

    static List<String> dashboardContentLines(List<String> lines, int contentRows) {
        if (lines == null || lines.isEmpty() || contentRows <= 0) return List.of();
        if (lines.size() <= contentRows) return List.copyOf(lines);
        if (contentRows == 1) return List.of(lines.get(lines.size() - 1));

        int leadingRows = Math.max(0, contentRows - 2);
        List<String> visible = new ArrayList<>(contentRows);
        visible.addAll(lines.subList(0, leadingRows));
        visible.add(lines.get(lines.size() - 1));
        int hidden = lines.size() - visible.size();
        visible.add("… " + hidden + " more details");
        return List.copyOf(visible);
    }

    private String truncateDashboardLine(String value, int maxColumns) {
        AttributedString text = TerminalRowText.fromAnsi(value == null ? "" : value);
        if (text.columnLength() <= maxColumns) return toAnsi(text);
        int bodyColumns = Math.max(0, maxColumns - 1);
        return toAnsi(text.columnSubSequence(0, bodyColumns)) + "…";
    }

    private String renderContentRegion(List<String> lines, boolean preserveHeader,
                                       boolean clearInputRow) {
        int top = scrollTop();
        int regionBottom = transcriptScrollRegionBottom();
        int contentBottom = transcriptBottom();
        StringBuilder frame = new StringBuilder();
        frame.append(ESC).append(top).append(';').append(regionBottom).append('r');
        List<String> visible = visibleContentLines(lines, preserveHeader);
        int rows = contentBottom - top + 1;
        // The floating viewport shortcut overlays the last content row, so its
        // current text joins that row's identity. A visibility flip therefore
        // repaints exactly that row. Split⇄full-width layout changes move the
        // shared sidebar column: they must force one full repaint, otherwise
        // collapsed sidebar pixels survive as debris on untouched rows.
        boolean split = activePaneLayout().split();
        String controlText = renderScrollToBottomControl();
        boolean controlOnLastRow = !controlText.isEmpty()
                && scrollToBottomControlY() == contentBottom - 1;
        int previewStamp = previewOverlayStamp();
        if (paintedContentRows == null || paintedContentRows.length != rows
                || paintedContentTop != top || paintedContentBottom != contentBottom
                || paintedSplit != split) {
            // Geometry or pane layout changed: repaint everything once.
            paintedContentRows = new String[rows];
            paintedContentTop = top;
            paintedContentBottom = contentBottom;
            paintedSplit = split;
        }
        for (int row = top; row <= contentBottom; row++) {
            int index = row - top;
            String content = index < visible.size() ? visible.get(index) : "";
            String key = content + "\u0000" + previewStamp
                    + (controlOnLastRow && index == rows - 1 ? "\u0000" + controlText : "");
            if (key.equals(paintedContentRows[index])) continue;
            paintedContentRows[index] = key;
            frame.append(ESC).append(row).append(";1H").append(ESC).append("2K");
            if (!content.isEmpty()) frame.append(content);
        }
        frame.append(imageGraphics.render(
                isImagePreviewView() && !temporaryWindowActive ? previewImage : null,
                terminal, previewImage != null && KittyImagePreview.eligible(terminal, uiConfig.getImageProtocol()),
                top + 1, getChatColumns(), contentBottom - top));
        if (clearInputRow) {
            for (int inputRow = inputTop(); inputRow <= scrollBottom(); inputRow++) {
                frame.append(ESC).append(inputRow).append(";1H").append(ESC).append("2K");
            }
        }
        if (lineReader != null) {
            frame.append(activeInputRegionSequence());
        } else {
            frame.append(ESC).append(inputAnchorRow()).append(";1H");
        }
        return frame.toString();
    }

    /**
     * Forget what the last frame believed was on screen in the transcript
     * region. Required after any full-screen clear ({@code ESC[2J}), terminal
     * (re)attachment, or external write that may have clobbered content rows,
     * so the next frame repaints the whole region unconditionally.
     * Caller must hold {@code drawLock}.
     */
    private void invalidatePaintedContentRows() {
        paintedContentRows = null;
        paintedContentTop = Integer.MIN_VALUE;
        paintedContentBottom = Integer.MIN_VALUE;
    }

    /**
     * Fingerprint of the kitty image overlay so a preview appearing,
     * disappearing or being replaced repaints the rows it covers even when
     * their text is unchanged. Overlay geometry is already captured by the
     * row cache's structural key (top, bottom, row count), so only overlay
     * identity and liveness belong here. Returns 0 when no overlay is live.
     */
    private int previewOverlayStamp() {
        if (previewImage == null || !isImagePreviewView() || temporaryWindowActive) return 0;
        return System.identityHashCode(previewImage);
    }

    /** Paint only the right column. The caller restores or anchors the input cursor. */
    private String renderSidebarRegion() {
        PaneLayout panes = activePaneLayout();
        if (!panes.split()) return "";
        List<String> rows = sidebar.render(uiConfig, panes.sidebarColumns(), sidebarCapacity());
        boolean latestVisible = isSidebarLatestControlVisible();
        StringBuilder frame = new StringBuilder();
        for (int row = scrollTop(); row <= sidebarBottom(); row++) {
            int index = row - scrollTop();
            frame.append(ESC).append(row).append(';').append(panes.chatColumns() + 1).append('H')
                    .append(RESET).append(ESC).append('K').append(DIM).append('│').append(RESET);
            if (index < rows.size()) frame.append(rows.get(index));
        }
        if (latestVisible) {
            frame.append(ESC).append(sidebarLatestControlY() + 1).append(';')
                    .append(sidebarLatestControlX(panes) + 1).append('H')
                    .append(BOLD).append(CYAN).append(INVERSE).append(SIDEBAR_LATEST_CONTROL).append(RESET);
        }
        return frame.toString();
    }

    /** Whether the floating sidebar "latest" shortcut should currently be shown. */
    public boolean isSidebarLatestControlVisible() {
        synchronized (drawLock) {
            PaneLayout layout = activePaneLayout();
            return layout.split()
                    && layout.sidebarColumns() > AnsiConstants.visibleLength(SIDEBAR_LATEST_CONTROL) + 2
                    && sidebar.isScrolledAwayFromLatest(uiConfig, layout.sidebarColumns(), sidebarCapacity());
        }
    }

    /** Zero-based floating-control column, centered within the sidebar pane's cells. */
    private int sidebarLatestControlX(PaneLayout panes) {
        int paneStart = panes.chatColumns() + 1;
        int controlWidth = AnsiConstants.visibleLength(SIDEBAR_LATEST_CONTROL);
        return paneStart + Math.max(0, (panes.sidebarColumns() - controlWidth) / 2);
    }
    /** Zero-based row of the sidebar pane's last row. */
    private int sidebarLatestControlY() { return sidebarBottom() - 1; }

    /** Paint a floating bottom-center shortcut over the scrolled transcript. */
    private String renderScrollToBottomControl() {
        if (!isScrollToBottomControlVisible()) return "";
        return ESC + (scrollToBottomControlY() + 1) + ";"
                + (scrollToBottomControlX() + 1) + "H"
                + BOLD + CYAN + INVERSE + SCROLL_TO_BOTTOM_CONTROL + RESET;
    }

    private String renderQueueRegion() {
        int rows = getQueueRegionRows();
        if (rows <= 0) return "";
        int top = queueTop();
        StringBuilder frame = new StringBuilder();
        for (int row = top; row < top + rows; row++) {
            frame.append(ESC).append(row).append(";1H").append(ESC).append("2K");
        }
        List<String> visible = visibleQueueLines();
        for (int i = 0; i < visible.size() && i < rows; i++) {
            AttributedString text = TerminalRowText.fromAnsi(visible.get(i));
            frame.append(ESC).append(top + i).append(";1H")
                    .append(toAnsi(text.columnSubSequence(0, Math.min(getChatColumns(), text.columnLength()))));
        }
        return frame.toString();
    }

    List<String> visibleQueueLines() {
        int rows = getQueueRegionRows();
        if (rows <= 0) return List.of();
        List<MessageQueue.QueuedMessage> messages =
                messageQueue == null ? List.of() : messageQueue.getAll();
        int width = Math.max(1, footerWidth());
        if (messages.isEmpty()) {
            return List.of();
        }

        if (rows == 1) {
            MessageQueue.QueuedMessage next = messages.get(0);
            return List.of(renderer.cyan(" Queue " + messages.size() + " · next ["
                    + next.getId() + "] ")
                    + truncateQueueLine(singleLine(next.getContent()), Math.max(8, width - 30)));
        }

        int itemSlots = rows - 1;
        int shown = Math.min(itemSlots, messages.size());
        int hidden = messages.size() - shown;
        List<String> lines = new ArrayList<>(rows);
        String header = " Queue · " + messages.size() + " pending · ↑ edits latest"
                + (hidden > 0 ? " · +" + hidden + " more" : "");
        lines.add(renderer.bold(renderer.cyan(truncateQueueLine(header, width))));
        List<Integer> visibleIndexes = new ArrayList<>(shown);
        for (int i = 0; i < shown; i++) visibleIndexes.add(i);
        int editingIndex = -1;
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i).getStatus()
                    == MessageQueue.QueuedMessage.QueuedMessageStatus.EDITING) {
                editingIndex = i;
                break;
            }
        }
        // The upcoming item is always pinned. If an edit lease belongs to a
        // message beyond the visible head, pin that item in the final slot too.
        if (editingIndex >= shown && shown > 1) {
            visibleIndexes.set(shown - 1, editingIndex);
        }
        for (int visibleIndex : visibleIndexes) {
            MessageQueue.QueuedMessage message = messages.get(visibleIndex);
            boolean editing = message.getStatus()
                    == MessageQueue.QueuedMessage.QueuedMessageStatus.EDITING;
            String role = visibleIndex == 0
                    ? "→ upcoming" : "  queued " + (visibleIndex + 1);
            String prefix = " " + role + " [" + message.getId() + "] ";
            String content = truncateQueueLine(
                    singleLine(message.getContent()), Math.max(8, width - prefix.length() - 12));
            String suffix = editing ? renderer.yellow("  ✎ editing") : "";
            lines.add((visibleIndex == 0 ? renderer.cyan(prefix) : renderer.dim(prefix))
                    + content + suffix);
        }
        return List.copyOf(lines);
    }

    private static String singleLine(String value) {
        return value == null ? "" : value.replaceAll("\\s+", " ").strip();
    }

    private static String truncateQueueLine(String value, int maxLength) {
        if (value == null || maxLength <= 0) return "";
        if (value.length() <= maxLength) return value;
        return value.substring(0, Math.max(0, maxLength - 1)) + "…";
    }

    private void replaceScrollRegion(List<String> lines, boolean preserveHeader) {
        replaceScrollRegion(lines, preserveHeader, false);
    }

    /**
     * Repaint the transcript and optionally clear the row owned by JLine's
     * current prompt. Modal windows use the clearing form when transitioning
     * between nested readLine calls; normal asynchronous redraws must leave
     * the live input row to JLine.
     */
    private void replaceScrollRegion(List<String> lines, boolean preserveHeader,
                                     boolean clearInputRow) {
        if (!started) {
            return;
        }
        // Never query JLine's reader lock while holding drawLock. The redraw
        // worker takes the inverse order (reader lock, then drawLock), so checking
        // isReading here would deadlock a producer during an active prompt.
        LineReader reader = lineReader;
        if (reader != null) {
            if (clearInputRow) {
                // Modal transitions are invoked between nested readLine calls on
                // the dispatch thread. Complete the destructive clear now so it
                // cannot race the next prompt after JLine releases its lock.
                renderFrame(false, true);
            } else {
                requestRedraw();
            }
            return;
        }
        writeTerminal(renderContentRegion(lines, preserveHeader, clearInputRow)
                + renderScrollToBottomControl() + SAVE_CURSOR + renderSidebarRegion() + RESTORE_CURSOR);
    }

    private List<String> visibleContentLines(List<String> lines, boolean preserveHeader) {
        VisibleVisualRows visible = visibleVisualRows(lines, preserveHeader);
        if (visible.rows().isEmpty()) return List.of();
        SelectionRange selection = selectionRangeLocked(visible.allRows());
        List<String> rendered = new ArrayList<>(visible.rows().size());
        for (int i = 0; i < visible.rows().size(); i++) {
            rendered.add(renderVisualRow(
                    visible.rows().get(i), visible.absoluteIndexes().get(i), selection));
        }
        return List.copyOf(rendered);
    }

    private VisibleVisualRows visibleVisualRows(List<String> lines, boolean preserveHeader) {
        int capacity = transcriptCapacity();
        List<VisualRow> allRows = selectableVisualRows(lines, preserveHeader);
        if (allRows.isEmpty()) return new VisibleVisualRows(allRows, List.of(), List.of());
        int offset = clampScrollOffset(contentScrollOffset, lines, preserveHeader);
        if (preserveHeader && capacity > 1) {
            int bodyCapacity = capacity - 1;
            int bodySize = allRows.size() - 1;
            int end = temporaryWindowActive ? Math.min(bodySize, offset + bodyCapacity)
                    : Math.max(0, bodySize - offset);
            int start = temporaryWindowActive ? offset : Math.max(0, end - bodyCapacity);
            List<VisualRow> visible = new ArrayList<>(capacity);
            List<Integer> indexes = new ArrayList<>(capacity);
            visible.add(allRows.get(0));
            indexes.add(0);
            for (int index = start; index < end; index++) {
                visible.add(allRows.get(index + 1));
                indexes.add(index + 1);
            }
            return new VisibleVisualRows(allRows, List.copyOf(visible), List.copyOf(indexes));
        }
        int end = temporaryWindowActive ? Math.min(allRows.size(), offset + capacity)
                : Math.max(0, allRows.size() - offset);
        int start = temporaryWindowActive ? offset : Math.max(0, end - capacity);
        List<Integer> indexes = new ArrayList<>(end - start);
        for (int index = start; index < end; index++) indexes.add(index);
        return new VisibleVisualRows(
                allRows, List.copyOf(allRows.subList(start, end)), List.copyOf(indexes));
    }

    private int clampScrollOffset(int requested, List<String> lines, boolean preserveHeader) {
        int capacity = transcriptCapacity();
        int bodyCount = transcriptLayout(lines, preserveHeader).bodyRows();
        int bodyCapacity = preserveHeader && capacity > 1 ? capacity - 1 : capacity;
        int maximum = Math.max(0, bodyCount - Math.max(1, bodyCapacity));
        return Math.max(0, Math.min(requested, maximum));
    }


    /**
     * Convert retained logical lines into bounded terminal rows. JLine performs
     * ANSI-aware column measurement, including wide Unicode, while width-1 keeps
     * the terminal's automatic right-margin wrap from advancing into input.
     */
    private List<String> visualRows(List<String> lines) {
        List<VisualRow> visualRows = visualRowsWithMetadata(lines, 0);
        if (visualRows.isEmpty()) return List.of();
        List<String> rows = new ArrayList<>(visualRows.size());
        for (VisualRow row : visualRows) rows.add(toAnsi(row.text()));
        return rows;
    }

    /**
     * Columns a transcript row may fill: one short of the terminal, so the
     * terminal's automatic right-margin wrap never advances into input. Output
     * that spans a whole row, such as a panel, must be sized to this; a
     * terminal-wide panel wraps every line and leaves its right border on a
     * row of its own, where a copied line picks it up.
     */
    public static int transcriptColumns(int terminalWidth) {
        return Math.max(1, (terminalWidth > 0 ? terminalWidth : 80) - 1);
    }

    private List<VisualRow> visualRowsWithMetadata(List<String> lines, int logicalLineOffset) {
        if (lines == null || lines.isEmpty()) return List.of();
        int width = getChatColumns();
        List<VisualRow> rows = new ArrayList<>(lines.size());
        for (int logicalLine = 0; logicalLine < lines.size(); logicalLine++) {
            int lineIndex = logicalLineOffset + logicalLine;
            for (WrappedRow wrapped : wrapLogicalLine(lines.get(logicalLine), width)) {
                rows.add(new VisualRow(wrapped.text(), lineIndex, wrapped.links()));
            }
        }
        return List.copyOf(rows);
    }

    private List<WrappedRow> wrapLogicalLine(String line, int width) {
        String key = line == null ? "" : line;
        synchronized (wrappedLineCache) {
            if (wrappedLineCacheWidth != width) {
                wrappedLineCache.clear();
                wrappedLineCacheWidth = width;
            }
            List<WrappedRow> cached = wrappedLineCache.get(key);
            if (cached != null) {
                return cached;
            }
        }
        List<WrappedRow> computed = computeWrappedLine(key, width);
        synchronized (wrappedLineCache) {
            if (wrappedLineCacheWidth == width) {
                wrappedLineCache.put(key, computed);
            }
        }
        return computed;
    }

    private List<WrappedRow> computeWrappedLine(String line, int width) {
        AttributedString attributed = TerminalRowText.fromAnsi(line);
        List<Hyperlink> links = webLinks(attributed.toString());
        List<AttributedString> wrapped = attributed.columnSplitLength(width);
        if (wrapped.isEmpty()) {
            return List.of(new WrappedRow(AttributedString.EMPTY, List.of()));
        }
        List<WrappedRow> rows = new ArrayList<>(wrapped.size());
        int offset = 0;
        for (AttributedString row : wrapped) {
            List<Hyperlink> rowLinks = links.isEmpty() ? List.of() : new ArrayList<>();
            if (!links.isEmpty()) {
                for (Hyperlink link : links) {
                    int from = Math.max(0, link.start() - offset);
                    int to = Math.min(row.length(), link.end() - offset);
                    if (from < to) rowLinks.add(new Hyperlink(from, to, link.target()));
                }
            }
            rows.add(new WrappedRow(row, rowLinks.isEmpty() ? List.of() : List.copyOf(rowLinks)));
            offset += row.length();
        }
        return List.copyOf(rows);
    }

    private List<VisualRow> selectableVisualRows(List<String> lines, boolean preserveHeader) {
        return transcriptLayout(lines, preserveHeader).rows();
    }

    private TranscriptLayout transcriptLayout(List<String> lines, boolean preserveHeader) {
        int columns = getChatColumns();
        boolean pinHeader = preserveHeader && transcriptCapacity() > 1;
        TranscriptLayout cached = transcriptLayout;
        // Active content is immutable and replaced on every edit. Identity avoids
        // an O(history) equality/hash walk on every status tick or selection move.
        if (cached != null && cached.source() == lines && cached.columns() == columns
                && cached.preserveHeader() == preserveHeader && cached.pinHeader() == pinHeader) {
            return cached;
        }
        if (lines == contentViewLines && cached != null && cached.source() == lines
                && (cached.columns() != columns || cached.pinHeader() != pinHeader)) {
            clearTranscriptSelectionLocked();
        }
        List<VisualRow> rows = visualRowsWithMetadata(lines, 0);
        int headerRows = 0;
        if (pinHeader) {
            while (headerRows < rows.size() && rows.get(headerRows).logicalLine() == 0) headerRows++;
        }
        int bodyRows = rows.size() - headerRows;
        if (pinHeader && headerRows > 1) {
            List<VisualRow> pinned = new ArrayList<>(bodyRows + 1);
            pinned.add(rows.get(0));
            pinned.addAll(rows.subList(headerRows, rows.size()));
            rows = List.copyOf(pinned);
        }
        TranscriptLayout layout = new TranscriptLayout(lines, columns, preserveHeader, pinHeader, rows, bodyRows);
        transcriptLayoutBuilds++;
        // Selection comparison can inspect an old snapshot; do not retain it or
        // evict the active layout merely to compare two transient snapshots.
        if (lines == contentViewLines) transcriptLayout = layout;
        return layout;
    }

    private String renderVisualRow(VisualRow row, int rowIndex, SelectionRange selection) {
        AttributedString text = row.text();
        if (selection != null
                && rowIndex >= selection.start().row()
                && rowIndex <= selection.end().row()) {
            int start = rowIndex == selection.start().row() ? selection.start().column() : 0;
            int end = rowIndex == selection.end().row()
                    ? selection.end().column() : text.columnLength();
            text = inverseColumns(text, start, end);
        }
        if (!renderer.isAnsiEnabled() || row.links().isEmpty()) return toAnsi(text);
        // Emit OSC 8 only after JLine has wrapped and styled the visible cells.
        // Every wrapped fragment links to the complete URL; copying uses the
        // original attributed text and never includes terminal control sequences.
        StringBuilder linked = new StringBuilder();
        int offset = 0;
        for (Hyperlink link : row.links()) {
            linked.append(toAnsi(text.subSequence(offset, link.start())));
            linked.append("\033]8;;").append(link.target()).append("\033\\");
            linked.append(toAnsi(text.subSequence(link.start(), link.end())));
            linked.append("\033]8;;\033\\");
            offset = link.end();
        }
        return linked.append(toAnsi(text.subSequence(offset, text.length()))).toString();
    }

    private static List<Hyperlink> webLinks(String text) {
        List<Hyperlink> links = new ArrayList<>();
        var matcher = WEB_LINK.matcher(text);
        while (matcher.find()) {
            String target = matcher.group();
            // Rendered Markdown links may have a surrounding pair of parentheses.
            if (matcher.start() > 0 && text.charAt(matcher.start() - 1) == '(' && target.endsWith(")")) {
                target = target.substring(0, target.length() - 1);
            }
            try {
                URI uri = URI.create(target);
                if (uri.getHost() != null) {
                    links.add(new Hyperlink(matcher.start(), matcher.start() + target.length(), uri.toASCIIString()));
                }
            } catch (IllegalArgumentException ignored) {
                // Malformed URLs remain ordinary, selectable text.
            }
        }
        return links;
    }

    private AttributedString inverseColumns(AttributedString text, int start, int end) {
        int length = text.columnLength();
        int from = Math.max(0, Math.min(start, length));
        int to = Math.max(from, Math.min(end, length));
        if (from == to) return text;
        AttributedStringBuilder highlighted = new AttributedStringBuilder(text.length());
        highlighted.append(text.columnSubSequence(0, from));
        AttributedString selected = text.columnSubSequence(from, to);
        for (int i = 0; i < selected.length(); i++) {
            highlighted.append(selected.subSequence(i, i + 1), selected.styleAt(i).inverse());
        }
        highlighted.append(text.columnSubSequence(to, length));
        return highlighted.toAttributedString();
    }

    private String toAnsi(AttributedString text) {
        Terminal active = terminal;
        return active == null ? text.toAnsi() : text.toAnsi(active);
    }

    private SelectionPoint selectionPointAt(int x, int y, boolean clampToTranscript) {
        return selectionPointAt(x, y, clampToTranscript, false);
    }

    private SelectionPoint selectionPointAt(
            int x, int y, boolean clampToTranscript, boolean preferBodyAtPinnedTop) {
        if (!clampToTranscript && (x < 0 || x >= getChatColumns())) return null;
        VisibleVisualRows visible = visibleVisualRows(contentViewLines, contentViewPinsHeader);
        if (visible.rows().isEmpty()) return null;
        int top = scrollTop() - 1;
        int bottom = Math.min(transcriptBottomY(), top + visible.rows().size() - 1);
        if (!clampToTranscript && (y < top || y > bottom)) return null;
        int rowOnScreen = Math.max(top, Math.min(y, bottom)) - top;
        if (preferBodyAtPinnedTop && contentViewPinsHeader
                && y <= top && visible.rows().size() > 1) {
            rowOnScreen = 1;
        }
        VisualRow row = visible.rows().get(rowOnScreen);
        int column = Math.max(0, Math.min(x, row.text().columnLength()));
        return new SelectionPoint(visible.absoluteIndexes().get(rowOnScreen), column);
    }

    private boolean autoScrollSelectionAt(int y) {
        int next = selectionScrollOffsetAt(y);
        if (next == contentScrollOffset) return false;
        contentScrollOffset = next;
        return true;
    }

    private void scheduleSelectionAutoScrollLocked() {
        if (selectionAutoScrollScheduled || !selectionDragging || !selectionEdgeScrollArmed
                || !selectionAtScrollableEdge()) {
            return;
        }
        selectionAutoScrollScheduled = true;
        long version = selectionVersion;
        CompletableFuture.delayedExecutor(75, TimeUnit.MILLISECONDS).execute(() -> {
            synchronized (drawLock) {
                if (version != selectionVersion) return;
                selectionAutoScrollScheduled = false;
                if (!selectionDragging
                        || !selectionBelongsToActiveView()) {
                    return;
                }
                boolean changed = autoScrollSelectionAt(selectionPointerY);
                SelectionPoint point = selectionPointAt(
                        selectionPointerX, selectionPointerY, true, true);
                if (point != null && !point.equals(selectionActiveCell)) {
                    selectionActiveCell = point;
                    changed = true;
                }
                if (changed) replaceScrollRegion(contentViewLines, contentViewPinsHeader);
                if (changed) scheduleSelectionAutoScrollLocked();
            }
        });
    }

    private boolean selectionAtScrollableEdge() {
        return selectionScrollOffsetAt(selectionPointerY) != contentScrollOffset;
    }

    private int selectionScrollOffsetAt(int y) {
        int delta = y <= scrollTop() - 1 ? 1 : y >= transcriptBottomY() ? -1 : 0;
        // Temporary documents count from their top; live transcripts count from
        // their bottom. Drag scrolling must follow the same direction as wheel scrolling.
        if (temporaryWindowActive) delta = -delta;
        return clampScrollOffset(contentScrollOffset + delta, contentViewLines, contentViewPinsHeader);
    }

    private int transcriptBottomY() {
        return transcriptBottom() - 1;
    }

    private boolean selectionBelongsToActiveView() {
        return selectionViewKey != null && selectionViewKey.equals(contentViewKey);
    }

    private SelectionRange selectionRangeLocked() {
        return selectionRangeLocked(selectableVisualRows(contentViewLines, contentViewPinsHeader));
    }

    private SelectionRange selectionRangeLocked(List<VisualRow> rows) {
        if (!selectionBelongsToActiveView()
                || selectionAnchorCell == null || selectionActiveCell == null
                || rows.isEmpty() || selectionAnchorCell.equals(selectionActiveCell)) {
            return null;
        }
        boolean forward = comparePoints(selectionAnchorCell, selectionActiveCell) < 0;
        SelectionPoint firstCell = forward ? selectionAnchorCell : selectionActiveCell;
        SelectionPoint lastCell = forward ? selectionActiveCell : selectionAnchorCell;
        if (firstCell.row() < 0 || lastCell.row() >= rows.size()) return null;
        AttributedString firstRow = rows.get(firstCell.row()).text();
        AttributedString lastRow = rows.get(lastCell.row()).text();
        int startColumn = glyphStartColumn(firstRow, firstCell.column());
        int endColumn = glyphEndColumn(lastRow, lastCell.column());
        SelectionPoint start = new SelectionPoint(firstCell.row(), startColumn);
        SelectionPoint end = new SelectionPoint(lastCell.row(), endColumn);
        return comparePoints(start, end) < 0 ? new SelectionRange(start, end) : null;
    }

    private static int comparePoints(SelectionPoint left, SelectionPoint right) {
        int row = Integer.compare(left.row(), right.row());
        return row != 0 ? row : Integer.compare(left.column(), right.column());
    }

    private static int glyphStartColumn(AttributedString text, int requestedColumn) {
        return glyphBoundary(text, requestedColumn, false);
    }

    private static int glyphEndColumn(AttributedString text, int requestedColumn) {
        return glyphBoundary(text, requestedColumn, true);
    }

    private static int glyphBoundary(
            AttributedString text, int requestedColumn, boolean afterGlyph) {
        int target = Math.max(0, Math.min(requestedColumn, text.columnLength()));
        int column = 0;
        for (int index = 0; index < text.length();) {
            int codePoint = text.codePointAt(index);
            int width = text.isHidden(index) ? 0 : Math.max(0, WCWidth.wcwidth(codePoint));
            if (width > 0 && target < column + width) {
                return afterGlyph ? column + width : column;
            }
            column += width;
            index += Character.charCount(codePoint);
        }
        return column;
    }

    private boolean selectionStableAcross(
            List<String> previousLines,
            boolean previousPreservesHeader,
            List<String> nextLines,
            boolean nextPreservesHeader) {
        if (!selectionBelongsToActiveView()
                || selectionAnchorCell == null || selectionActiveCell == null) {
            return true;
        }
        List<VisualRow> previous = selectableVisualRows(previousLines, previousPreservesHeader);
        List<VisualRow> next = selectableVisualRows(nextLines, nextPreservesHeader);
        int lastSelectedRow = Math.max(selectionAnchorCell.row(), selectionActiveCell.row());
        if (lastSelectedRow >= previous.size() || lastSelectedRow >= next.size()) return false;
        for (int row = 0; row <= lastSelectedRow; row++) {
            VisualRow before = previous.get(row);
            VisualRow after = next.get(row);
            if (before.logicalLine() != after.logicalLine()
                    || !before.text().equals(after.text())) {
                return false;
            }
        }
        return true;
    }

    private boolean clearTranscriptSelectionLocked() {
        boolean changed = selectionAnchorCell != null || selectionActiveCell != null
                || selectionDragging || selectionViewKey != null;
        selectionAnchorCell = null;
        selectionActiveCell = null;
        selectionDragging = false;
        selectionViewKey = null;
        selectionAutoScrollScheduled = false;
        selectionVersion++;
        return changed;
    }

    private int transcriptCapacity() {
        return Math.max(1, transcriptBottom() - scrollTop() + 1);
    }

    /**
     * Re-establish the scroll region. Call before JLine readLine() since
     * JLine may reset scroll regions.
     */
    public void reestablishScrollRegion() {
        if (!started) return;
        synchronized (drawLock) {
            setScrollRegion();
        }
    }

    // ── Convenience state setters (delegate to bars) ──────────────────────

    public void setAgentName(String name) {
        topBar.setAgentName(name);
        statusBar.setActiveAgent(name);
        if (started) redrawBars();
    }

    public void setSessionId(String sessionId) {
        topBar.setSessionId(sessionId);
        if (started) redrawBars();
    }

    public void setMode(String mode) {
        topBar.setMode(mode);
        if (started) redrawBars();
    }

    public void setPlanningMode(boolean planning) {
        topBar.setPlanningMode(planning);
        statusBar.setPlanningMode(planning);
        if (started) redrawBars();
    }

    public void setEnforcerActive(boolean active) {
        topBar.setEnforcerActive(active);
        statusBar.setEnforcerActive(active);
        if (started) redrawBars();
    }

    /** Live token usage summary rendered on top-bar row 2 when idle. */
    public void setTokenSummary(String summary) {
        topBar.setTokenSummary(summary);
        if (started) redrawBars();
    }

    /** Last measured request input / context window, separate from session billing. */
    public void setContextSummary(String summary) {
        topBar.setContextSummary(summary);
        if (started) redrawBars();
    }

    /** Judge session summary (calls + tokens) rendered next to the token summary. */
    public void setJudgeTokenSummary(String summary) {
        topBar.setJudgeTokenSummary(summary);
        if (started) redrawBars();
    }

    /**
     * Which agents are running builds or holding a build lane, rendered
     * right-aligned on top-bar row 3, below the session-token row.
     */
    public void setBuildActivitySummary(String summary) {
        topBar.setBuildActivitySummary(summary);
        if (started) redrawBars();
    }

    // ── Internal ──────────────────────────────────────────────────────────

    /** Keep TUI cursor controls and JLine input on one ordered terminal stream. */
    private void writeTerminal(String text) {
        synchronized (drawLock) {
            if (!isCurrentAttachment()) return;
            terminal.writer().print(text);
            terminal.writer().flush();
        }
    }

    private void setScrollRegion() {
        int top = scrollTop();
        int bottom = scrollBottom();
        if (bottom <= top + 2) return; // Too small
        writeTerminal(scrollRegionSequence());
    }

    private void pollForTerminalResize() {
        if (!started) return;
        try {
            handleResize();
        } catch (RuntimeException ignored) {
            // Terminal teardown can race the final scheduled size check.
        }
    }

    // Caller holds the attachment write lock and drawLock.
    private boolean updateTerminalSize(Size size) {
        int previousHeight = terminalHeight;
        int previousWidth = terminalWidth;
        terminalHeight = size.getRows();
        terminalWidth = size.getColumns();
        if (terminalHeight <= 0) terminalHeight = 24;
        if (terminalWidth <= 0) terminalWidth = 80;
        if (previousWidth > 0 && previousWidth != terminalWidth) {
            synchronized (drawLock) {
                clearTranscriptSelectionLocked();
            }
        }
        return previousHeight != terminalHeight || previousWidth != terminalWidth;
    }

    private void fireResizeListeners() {
        for (Runnable listener : resizeListeners) {
            try {
                listener.run();
            } catch (RuntimeException ignored) {
                // A display listener must never break terminal resize handling.
            }
        }
    }
}
