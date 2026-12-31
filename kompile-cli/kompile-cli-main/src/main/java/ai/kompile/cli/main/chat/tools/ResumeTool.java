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

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.utils.HashUtils;
import ai.kompile.cli.main.chat.ChatHistory;
import ai.kompile.cli.main.chat.ChatSessionMetrics;
import ai.kompile.cli.main.chat.ChatUiSession;
import ai.kompile.cli.main.chat.ResumeAllCommand;
import ai.kompile.cli.main.chat.ResumeConfig;
import ai.kompile.cli.main.chat.SessionIndex;
import ai.kompile.cli.main.chat.SessionRegistry;
import ai.kompile.cli.main.chat.TranscriptLogScope;
import ai.kompile.cli.main.chat.format.ConversationExporter;
import ai.kompile.cli.main.chat.format.ConversationFormatter;
import ai.kompile.cli.main.chat.format.ConversationReader;
import ai.kompile.cli.main.chat.mcp.McpToolInjection;
import ai.kompile.cli.main.chat.render.AsciiRenderer;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.tools.ToolExecutionException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.EndOfFileException;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.IOError;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.Comparator;

/**
 * Resume Tool - Multi-tab TUI for browsing, searching, migrating, and resuming conversations.
 * <p>
 * Provides an interactive interface to:
 * <ul>
 *   <li>Browse conversations grouped by agent/source in a tabbed interface</li>
 *   <li>Search conversations by keyword, agent, or date range</li>
 *   <li>View conversation transcripts and metadata</li>
 *   <li>Migrate conversations between formats and agents</li>
 *   <li>Resume conversations with a designated agent via passthrough mode</li>
 * </ul>
 * <p>
 * Usage: Launch from the chat TUI or directly via {@code kompile resume}
 */
public class ResumeTool implements CliTool {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final DateTimeFormatter TIMESTAMP_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                    .withZone(ZoneId.systemDefault());

    // ANSI color codes
    private static final String RESET = "\033[0m";
    private static final String CYAN = "\033[36m";
    private static final String GREEN = "\033[32m";
    private static final String YELLOW = "\033[33m";
    private static final String RED = "\033[31m";
    private static final String MAGENTA = "\033[35m";
    private static final String WHITE = "\033[37m";
    private static final String DIM = "\033[2m";
    private static final String BOLD = "\033[1m";

    private Terminal terminal;
    private LineReader lineReader;
    private final TerminalRenderer terminalRenderer;
    private final AsciiRenderer ascii;
    private final ConversationImportTool importTool;
    private final ConversationFormatter formatter;
    private final ConversationReader reader;
    private final boolean mcpMode;

    // Current state
    private List<ConversationSummary> allConversations;
    private List<ConversationSummary> filteredConversations;
    private int currentTab = 0;
    private int pageStart = 0;
    private static final int PAGE_SIZE = 15;
    private static final String ALL_AGENTS_TAB = "all";
    private static final String ALL_AGENTS_TAB_LABEL = "All";
    private static final String STANDARD_CHAT_AGENT = "kompile";
    private static final String STANDARD_CHAT_TAB_LABEL = "Kompile Chat";
    private static final long LEGACY_WRAPPER_DEDUP_WINDOW_MILLIS = TimeUnit.MINUTES.toMillis(5);
    private String searchQuery = "";
    private String filterAgent = "";
    private String filterSource = "";
    private boolean loadedLocalOnly = true;
    private final Set<String> expandedConversationKeys = new HashSet<>();
    private final Map<String, List<String>> previewCache = new HashMap<>();
    private final Map<String, Optional<TranscriptLogScope.LockOwner>> activeOwnerCache = new HashMap<>();

    // Sort state
    private String sortField = "date"; // date, title, agent
    private boolean sortAscending = false; // default: most recent first for date

    /**
     * Disables every DECSET mouse-tracking mode (X10, button-motion, any-motion,
     * SGR/urxvt encodings) plus focus reporting and bracketed paste.
     *
     * <p>Standard chat leaves the real terminal's mouse capture on so the wheel
     * scrolls its managed transcript. The resume browser is a line-oriented
     * pager with no mouse widget, so any wheel report it inherits arrives at a
     * plain {@code self-insert} and is typed into the command prompt as literal
     * characters (e.g. {@code <64;20;5M}). The browser must therefore restore
     * native scrollback for the wheel itself, and re-assert after each agent
     * subprocess, which may exit with the modes still on.</p>
     */
    private static final String DISABLE_MOUSE_TRACKING =
            "\033[?9l\033[?1000l\033[?1001l\033[?1002l\033[?1003l\033[?1004l"
                    + "\033[?1005l\033[?1006l\033[?1007l\033[?1015l\033[?1016l\033[?2004l";

    // Scope state: local-only (current directory) vs all projects
    private boolean localOnly = true;
    private String currentWorkingDir = Path.of(System.getProperty("user.dir"))
            .toAbsolutePath().normalize().toString();

    private record LoadedConversation(String sessionId, List<ChatHistory.Turn> turns, String source, Path workingDirectory) {}

    /**
     * Constructor for MCP / non-interactive mode.
     * When {@code mcpMode} is true, NO terminal or line reader is created at all —
     * this avoids grabbing the system TTY, intercepting Ctrl+C signals, or changing
     * terminal attributes. Interactive browsing is disabled; search/resume/view/migrate
     * return structured data as text output. A real system terminal is only created
     * lazily if the 'browse' action is invoked.
     *
     * @param mcpMode true when running inside an MCP server (no interactive terminal needed)
     */
    public ResumeTool(boolean mcpMode) throws IOException {
        this.mcpMode = mcpMode;
        if (mcpMode || ChatUiSession.current().isIsolated()) {
            // Isolated chat keeps the host's terminal; data-only actions still work.
            // No terminal, no line reader — avoid all TTY/signal interference
            this.terminal = null;
            this.lineReader = null;
        } else {
            this.terminal = TerminalBuilder.builder().system(true).build();
            this.lineReader = LineReaderBuilder.builder().terminal(terminal).build();
        }
        this.terminalRenderer = new TerminalRenderer(true);
        this.ascii = new AsciiRenderer(terminalRenderer);
        this.importTool = new ConversationImportTool();
        this.formatter = new ConversationFormatter();
        this.reader = new ConversationReader();
        this.allConversations = new ArrayList<>();
        this.filteredConversations = new ArrayList<>();
    }

    /**
     * Constructor initializes a system terminal for legacy interactive use only.
     */
    public ResumeTool() throws IOException {
        this(false);
    }

    /**
     * Package-private constructor for testing with injected dependencies.
     */
    ResumeTool(Terminal terminal, LineReader lineReader, AsciiRenderer ascii,
               ConversationImportTool importTool, ConversationFormatter formatter,
               ConversationReader reader) {
        this.mcpMode = false;
        this.terminal = terminal;
        this.lineReader = lineReader;
        this.ascii = ascii;
        this.terminalRenderer = null; // Not used in test constructor
        this.importTool = importTool;
        this.formatter = formatter;
        this.reader = reader;
        this.allConversations = new ArrayList<>();
        this.filteredConversations = new ArrayList<>();
    }

    @Override
    public String id() {
        return "resume";
    }

    @Override
    public String description() {
        return "Interactive multi-tab tool for browsing, searching, migrating, and resuming conversations. " +
                "Allows loading migrated conversations into designated agents via passthrough mode.";
    }

    @Override
    public String compactHint() {
        return "Browse/search/view/resume saved conversations. Standard Kompile Chat transcript UUIDs and legacy " +
                "cli-* ids are resumed directly in Kompile; passthrough/emulated ids only name local transcripts, " +
                "so native agent resume uses the native_session_id from search/resume results.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectMapper om = JsonUtils.standardMapper();
        ObjectNode schema = om.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");

        ObjectNode action = props.putObject("action");
        action.put("type", "string");
        action.put("description", "Action: 'browse' (interactive TUI), 'search', 'recent' (list N most recent " +
                "tracked sessions), 'resume_all' (batch-restore recent sessions), 'migrate', 'resume', 'view', " +
                "'clear_locks' (repair stuck session-registry locks after a bad/corrupt shutdown)");

        ObjectNode query = props.putObject("query");
        query.put("type", "string");
        query.put("description", "Search query for filtering conversations");

        ObjectNode agent = props.putObject("agent");
        agent.put("type", "string");
        agent.put("description", "Filter by agent name (e.g., 'claude', 'codex', 'qwen')");

        ObjectNode source = props.putObject("source");
        source.put("type", "string");
        source.put("description", "Filter by source (e.g., 'kompile', 'claude-code', 'opencode')");

        ObjectNode scope = props.putObject("scope");
        scope.put("type", "string");
        scope.put("description", "Scope for 'search': 'local' (current directory, default) or 'all' (all projects)");

        ObjectNode sessionId = props.putObject("session_id");
        sessionId.put("type", "string");
        sessionId.put("description", "Session ID for view/migrate/resume actions; with 'clear_locks', " +
                "forces only that session's stuck lock back to resumable (omit to repair all)");

        ObjectNode targetAgent = props.putObject("target_agent");
        targetAgent.put("type", "string");
        targetAgent.put("description", "Target agent for resume/migrate actions. Omit to resume standard chats in Kompile and use Claude for other sessions.");

        ObjectNode outputFormat = props.putObject("output_format");
        outputFormat.put("type", "string");
        outputFormat.put("description", "Output format for migration: 'kompile', 'openai', 'anthropic', 'markdown', 'jsonl'");

        ObjectNode targetSessionId = props.putObject("target_session_id");
        targetSessionId.put("type", "string");
        targetSessionId.put("description", "UUID to use as the target session ID when resuming (instead of generating a new one)");

        ObjectNode limit = props.putObject("limit");
        limit.put("type", "integer");
        limit.put("description", "For 'recent'/'resume_all': how many sessions (default: the configured limit, 10 unless changed via 'kompile resume-all --set-recent N')");

        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public String permissionKey() {
        return null; // No special permission needed
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        try {
            if (context != null && context.getWorkingDirectory() != null) {
                String contextDirectory = context.getWorkingDirectory()
                        .toAbsolutePath().normalize().toString();
                if (!contextDirectory.equals(currentWorkingDir)) {
                    currentWorkingDir = contextDirectory;
                    conversationsLoaded = false;
                }
            }
            String action = params.has("action") ? params.get("action").asText() : "browse";

            switch (action.toLowerCase()) {
                case "browse":
                    return runInteractiveBrowser();
                case "search":
                    return runSearch(params);
                case "recent":
                    return runRecent(params);
                case "resume_all":
                case "resume-all":
                    return runResumeAll(params);
                case "clear_locks":
                case "unlock":
                    return runClearLocks(params);
                case "migrate":
                    return runMigrate(params);
                case "resume":
                    return runResume(params);
                case "view":
                    return runView(params);
                case "resolve":
                    return runResolve(params);
                default:
                    return ToolResult.error("Unknown action: " + action);
            }
        } catch (Exception e) {
            return ToolResult.error("Resume tool error: " + e.getMessage());
        }
    }

    /**
     * Resolve a user input string to a session ID.
     * If the input is a number, treat it as a display number from the current page.
     * Otherwise, treat it as a raw session ID — but also try alias resolution
     * (slug/customTitle) against Claude Code projects as a fallback.
     */
    private String resolveSessionId(String input) {
        try {
            int displayNum = Integer.parseInt(input);
            int index = renderedPageStart + displayNum - 1; // 1-based row on the logical page window
            if (displayNum > 0 && index >= renderedPageStart && index < renderedPageEnd) {
                return filteredConversations.get(index).sessionId();
            }
            // Index out of range — return null to signal invalid selection
            return null;
        } catch (NumberFormatException e) {
            // Not a number, resolve against both stored and displayed identifiers.
        }

        ConversationSummary listed = findListedConversation(input, IdentifierMatch.EXACT);
        if (listed == null) {
            listed = findListedConversation(input, IdentifierMatch.PREFIX);
        }
        if (listed != null) {
            return listed.sessionId();
        }

        // Try to resolve as a Claude Code alias (slug / customTitle) before returning raw
        try {
            String[] resolved = resolveClaudeCodeAlias(input, "claude-code");
            if (resolved != null) {
                return resolved[0];
            }
        } catch (Exception ignored) {}

        return input;
    }

    /**
     * Resolve a session ID from MCP action parameters.
     * If the input is a number, treat it as a 1-based index into the filteredConversations
     * list from the most recent search. If the list is empty (no prior search), attempt
     * to load all conversations first so that numeric indices still work.
     * If the input is not a number, treat it as a raw session ID or UUID.
     * Returns null if the numeric index is out of range.
     */
    private String resolveSessionIdFromSearchResults(String input) {
        String trimmed = input.trim();

        // Ensure we have conversations loaded for partial matching
        if (!conversationsLoaded) {
            loadAllConversations();
            searchQuery = "";
            filterAgent = "";
            filterSource = "";
            applyFilters();
        } else if (filteredConversations == null || filteredConversations.isEmpty()) {
            // Conversations loaded but filtered to empty — reset filters
            searchQuery = "";
            filterAgent = "";
            filterSource = "";
            applyFilters();
        }

        // Try numeric index first (1-based)
        try {
            int index = Integer.parseInt(trimmed);
            int zeroBasedIndex = index - 1;
            if (zeroBasedIndex >= 0 && zeroBasedIndex < filteredConversations.size()) {
                return filteredConversations.get(zeroBasedIndex).sessionId();
            }
            // Number but out of range — fall through to identifier matching.
        } catch (NumberFormatException e) {
            // Not a number — continue to identifier matching.
        }

        for (IdentifierMatch match : IdentifierMatch.values()) {
            ConversationSummary conversation = findListedConversation(trimmed, match);
            if (conversation != null) {
                return conversation.sessionId();
            }
        }

        // No match found — return the raw input so loadConversation can try
        // external sources (claude-code, codex, etc.) with it directly
        return trimmed;
    }

    private ConversationSummary findListedConversation(String selection, IdentifierMatch match) {
        ConversationSummary conversation = findUniqueIdentifierMatch(
                filteredConversations, selection, match);
        return conversation != null
                ? conversation
                : findUniqueIdentifierMatch(allConversations, selection, match);
    }

    private ConversationSummary findUniqueIdentifierMatch(
            List<ConversationSummary> conversations,
            String selection,
            IdentifierMatch match) {
        if (conversations == null || selection == null || selection.isBlank()) {
            return null;
        }
        List<ConversationSummary> matches = conversations.stream()
                .filter(conversation -> sessionIdentifierMatches(
                        conversation.sessionId(),
                        displaySessionIdentifier(conversation),
                        selection,
                        match))
                .toList();
        return matches.size() == 1 ? matches.get(0) : null;
    }

    static boolean sessionIdentifierMatches(
            String storedId,
            String displayedId,
            String selection,
            IdentifierMatch match) {
        if (selection == null || match == null) {
            return false;
        }
        String needle = selection.toLowerCase(Locale.ROOT);
        return identifierMatches(storedId, needle, match)
                || (!Objects.equals(storedId, displayedId)
                && identifierMatches(displayedId, needle, match));
    }

    private static boolean identifierMatches(
            String candidate,
            String lowerSelection,
            IdentifierMatch match) {
        if (candidate == null) {
            return false;
        }
        String normalized = candidate.toLowerCase(Locale.ROOT);
        return switch (match) {
            case EXACT -> normalized.equals(lowerSelection);
            case PREFIX -> normalized.startsWith(lowerSelection);
            case SUBSTRING -> normalized.contains(lowerSelection);
        };
    }

    enum IdentifierMatch {
        EXACT,
        PREFIX,
        SUBSTRING
    }

    /**
     * Run the interactive multi-tab browser.
     * In MCP mode, upgrades to a real system terminal for interactive use.
     */
    public ToolResult runInteractiveBrowser() {
        // Check at invocation, not construction: registered tools can predate the owner binding.
        // Stay outside the try/catch so rejection cannot enter terminal cleanup either.
        if (ChatUiSession.current().isIsolated()) {
            return ToolResult.error("Interactive resume browsing, migration, and launching are unavailable "
                    + "in multi-session chat: the host owns the physical terminal. "
                    + "Use search/recent/view or data-only resume/migrate actions instead.");
        }
        try {
            // In MCP mode, we started with no terminal — create one for interactive use
            if (terminal == null || lineReader == null) {
                this.terminal = TerminalBuilder.builder().system(true).build();
                this.lineReader = LineReaderBuilder.builder().terminal(terminal).build();
            }

            terminal.writer().print("\033[2J");
            terminal.writer().flush();
            // Standard chat leaves the real terminal in mouse-tracking mode for its
            // managed transcript wheel. This browser has no mouse binding, so reports
            // would land in the prompt as literal characters — restore native
            // scrollback for the wheel and keep JLine line-discipline clean.
            disableTerminalMouseTracking(terminal);
            // Small delay to let terminal settle after creation
            try { Thread.sleep(100); } catch (InterruptedException e) {}
            loadAllConversations();
            // Apply initial filters - this also sets the first tab's agent filter
            applyFilters();
            setFilterForCurrentTab();
            refreshView(); // re-apply with the tab filter set and load visible titles

            while (true) {
                renderMainView();
                disableTerminalMouseTracking(terminal);
                String input;
                try {
                    input = lineReader.readLine("> ");
                } catch (UserInterruptException e) {
                    // Ctrl+C pressed - treat as quit
                    input = "q";
                } catch (EndOfFileException e) {
                    // EOF (Ctrl+D) - treat as quit
                    input = "q";
                } catch (Exception e) {
                    // Terminal error, ask again
                    try { Thread.sleep(500); } catch (InterruptedException ie) {}
                    continue;
                }

                if (input == null || input.trim().isEmpty()) {
                    // readLine returned null or empty - terminal likely in inconsistent state
                    // Ask again instead of exiting
                    try { Thread.sleep(500); } catch (InterruptedException e) { break; }
                    continue;
                }

                // Handle multi-line piped input (each line is a separate command)
                String[] lines = input.split("\\r?\\n");
                boolean shouldQuit = false;
                for (String line : lines) {
                    line = line.trim();
                    if (line.isEmpty()) continue;
                    if (line.equalsIgnoreCase("q") || line.equalsIgnoreCase("quit")
                            || line.equalsIgnoreCase("back") || line.equalsIgnoreCase("b")
                            || line.equalsIgnoreCase("menu") || line.equalsIgnoreCase("setup")) {
                        shouldQuit = true;
                        break;
                    }
                    processCommand(line);
                    if (ai.kompile.cli.main.chat.SessionRestartLauncher.isRestartPending()) {
                        return ToolResult.success("Session restart requested.");
                    }
                }
                if (shouldQuit) {
                    // Clean up terminal state before exiting
                    terminal.writer().print("\033[2J");
                    terminal.writer().flush();
                    terminal.writer().print("\033[0m");
                    terminal.writer().print("\033[?25h");
                    terminal.writer().println();
                    terminal.writer().flush();
                    terminal.close();
                    return ToolResult.success("Quit resume tool");
                }
            }

            // Clean up terminal state before exiting
            terminal.writer().print("\033[2J");
            terminal.writer().flush();
            terminal.writer().print("\033[0m");
            terminal.writer().print("\033[?25h");
            terminal.writer().println();
            terminal.writer().flush();
            terminal.close();

            return ToolResult.success("Resume tool exited.");
        } catch (Exception e) {
            // Ensure terminal is cleaned up on exception to prevent resource leak
            try {
                terminal.writer().print("\033[2J");
                terminal.writer().flush();
                terminal.writer().print("\033[0m");
                terminal.writer().print("\033[?25h");
                terminal.writer().println();
                terminal.writer().flush();
                terminal.close();
            } catch (Exception closeError) {
                // Ignore cleanup errors
            }
            return ToolResult.error("Interactive browser error: " + e.getMessage());
        }
    }

    private void runResumeAllCommand(String args) {
        int exitCode = ResumeAllCommand.executeInline(args, (lines, question) -> {
            lines.forEach(terminal.writer()::println);
            terminal.writer().flush();
            return lineReader.readLine(question);
        });
        terminal.writer().println();
        terminal.writer().println(exitCode == 0
                ? GREEN + "Resume-all command completed." + RESET
                : RED + "Resume-all exited with code " + exitCode + "." + RESET);
        terminal.writer().println(DIM + "Press Enter to return to the browser..." + RESET);
        terminal.writer().flush();
        lineReader.readLine();
    }

    /**
     * Disable all real-terminal mouse tracking on {@code target} so the wheel
     * scrolls the host scrollback instead of reporting to the application.
     * Best-effort: the terminal may be shutting down or redirected.
     */
    static void disableTerminalMouseTracking(Terminal target) {
        if (target == null) return;
        try {
            target.writer().print(DISABLE_MOUSE_TRACKING);
            target.writer().flush();
        } catch (RuntimeException | IOError ignored) {
            // Native scrolling is best-effort; keyboard commands remain available.
        }
    }

    /**
     * Process a single command from the user.
     */
    private void processCommand(String input) {
        try {
            String[] parts = input.trim().split("\\s+", 2);
            String command = parts[0].toLowerCase();
            String rest = parts.length > 1 ? parts[1] : "";

            // Quick switch: just a number = switch agent tab
            if (command.matches("\\d+")) {
                switchTab(command);
                return;
            }

            switch (command) {
                case "h":
                case "help":
                    showHelp();
                    break;
                case "tab":
                case "t":
                    if (!rest.isEmpty()) {
                        switchTab(rest.trim());
                    }
                    break;
                case "search":
                case "s":
                    if (!rest.isEmpty()) {
                        searchQuery = rest;
                        resetPage();
                        refreshView();
                    }
                    break;
                case "filter":
                case "f":
                    if (!rest.isEmpty()) {
                        handleFilter(rest.trim());
                    }
                    break;
                case "view":
                case "v":
                    if (!rest.isEmpty()) {
                        String sid = resolveSessionId(rest.trim());
                        if (sid == null) {
                            terminal.writer().println(RED + "Invalid selection — number out of range." + RESET);
                            terminal.writer().flush();
                        } else {
                            viewConversation(sid);
                        }
                    }
                    break;
                case "expand":
                case "preview":
                case "x":
                    if (!rest.isEmpty()) {
                        toggleConversationExpansion(rest.trim());
                    }
                    break;
                case "migrate":
                case "m":
                    if (!rest.isEmpty()) {
                        String sid = resolveSessionId(rest.trim());
                        if (sid == null) {
                            terminal.writer().println(RED + "Invalid selection — number out of range." + RESET);
                            terminal.writer().flush();
                        } else {
                            migrateConversation(sid);
                        }
                    }
                    break;
                case "resume":
                case "r":
                    if (!rest.isEmpty()) {
                        // Support: resume <id> [uuid]
                        String[] resumeParts = rest.trim().split("\\s+", 2);
                        String sid = resolveSessionId(resumeParts[0]);
                        String targetUuid = resumeParts.length > 1 ? resumeParts[1].trim() : null;
                        if (sid == null) {
                            terminal.writer().println(RED + "Invalid selection — number out of range." + RESET);
                            terminal.writer().flush();
                        } else {
                            resumeConversation(sid, filterAgent, targetUuid);
                        }
                    }
                    break;
                case "resume-all":
                case "restore-all":
                    runResumeAllCommand(rest);
                    break;
                case "next":
                case "n":
                    nextPage();
                    break;
                case "prev":
                case "p":
                    prevPage();
                    break;
                case "page":
                    if (!rest.isEmpty()) {
                        goToPage(rest.trim());
                    }
                    break;
                case "sort":
                    if (!rest.isEmpty()) {
                        handleSort(rest.trim());
                    }
                    break;
                case "all":
                case "global":
                    // Load conversations from ALL projects, not just current directory
                    localOnly = false;
                    resetPage();
                    loadAllConversations();
                    setFilterForCurrentTab();
                    refreshView();
                    terminal.writer().println(GREEN + "  Loaded all conversations across all projects." + RESET);
                    terminal.writer().flush();
                    break;
                case "local":
                    // Switch back to local-only mode
                    localOnly = true;
                    resetPage();
                    loadAllConversations();
                    setFilterForCurrentTab();
                    refreshView();
                    terminal.writer().println(GREEN + "  Showing conversations for current directory only." + RESET);
                    terminal.writer().flush();
                    break;
                case "clear":
                case "c":
                    clearFilters();
                    break;
                case "back":
                case "b":
                case "menu":
                case "setup":
                    // Handled as quit in the main loop
                    break;
                case "":
                    break;
                default:
                    terminal.writer().println(RED + "Unknown command: " + command + RESET);
                    terminal.writer().flush();
                    break;
            }
        } catch (UserInterruptException e) {
            // User pressed Ctrl+C - treat as quit signal, handled by caller
        } catch (Exception e) {
            // Don't let command errors crash the interactive browser
            try {
                terminal.writer().println(RED + "Command error: " + e.getMessage() + RESET);
                terminal.writer().flush();
            } catch (Exception ignored) {
                // Terminal may be in bad state after subprocess exit
            }
        }
    }

    /**
     * Load conversations from kompile and external sources.
     * When localOnly is true, only loads sessions associated with the current working directory.
     */
    /**
     * Set of external session IDs that have been harvested into kompile transcripts.
     * These are excluded from external conversation listings to prevent duplicates.
     */
    private final Set<String> harvestedExternalIds = new HashSet<>();
    private final Map<String, Path> sessionFilePaths = new HashMap<>();
    // kompile session id (passthrough-*/emulated-*) → the underlying agent's REAL session id
    private final Map<String, String> nativeSessionIds = new HashMap<>();
    private boolean conversationsLoaded = false;

    private void loadAllConversations(boolean scopedLocalOnly) {
        boolean previousLocalOnly = this.localOnly;
        this.localOnly = scopedLocalOnly;
        try {
            loadAllConversations();
        } finally {
            this.localOnly = previousLocalOnly;
        }
    }

    private void loadAllConversations() {
        loadedLocalOnly = localOnly;
        allConversations.clear();
        harvestedExternalIds.clear();
        sessionFilePaths.clear();
        nativeSessionIds.clear();
        expandedConversationKeys.clear();
        previewCache.clear();
        activeOwnerCache.clear();

        // Load kompile sessions (always loaded - these are local passthrough sessions)
        try {
            List<ChatHistory.ConversationSummary> kompileSessions = localOnly
                    ? ChatHistory.listResumableConversations(Path.of(currentWorkingDir))
                    : ChatHistory.listResumableConversations();
            for (ChatHistory.ConversationSummary session : kompileSessions) {
                if (!isResumableKompileSession(session.sessionId())) {
                    continue;
                }
                String normalizedAgent = normalizeAgentName(session.agent());
                // Collect both recorded and canonical native IDs for stable deduplication.
                for (String harvestedId : session.harvestedSourceIds()) {
                    harvestedExternalIds.add(harvestedId);
                    String canonicalId = ChatHistory.normalizeNativeSessionId(
                            harvestedId, normalizedAgent);
                    if (canonicalId != null && !canonicalId.isBlank()) {
                        harvestedExternalIds.add(canonicalId);
                    }
                }
                // The last harvested id IS the underlying agent's real session id —
                // the one native resume must be given instead of the kompile id.
                String nativeId = null;
                if (!session.harvestedSourceIds().isEmpty()) {
                    nativeId = ChatHistory.normalizeNativeSessionId(
                            session.harvestedSourceIds().get(session.harvestedSourceIds().size() - 1),
                            normalizedAgent);
                    if (nativeId != null) {
                        nativeSessionIds.put(session.sessionId(), nativeId);
                    }
                }
                // Literal standard chat historically recorded a blank/coder agent, which
                // produced an empty or misleading tab in the resume picker. Give it a
                // stable Kompile identity while retaining provider labels for wrappers.
                String displayAgent = isStandardKompileChatSession(
                        session.sessionId(), "kompile", normalizedAgent, nativeId)
                        ? "kompile"
                        : normalizedAgent;
                allConversations.add(new ConversationSummary(
                        session.sessionId(),
                        ai.kompile.cli.common.chat.sources.KompileTranscriptFormat.normalizeTitle(session.title()),
                        session.started(),
                        displayAgent,
                        "kompile",
                        formatDate(session.lastModified()),
                        session.lastModified(),
                        -1,
                        session.workingDirectory()
                ));
            }
        } catch (Exception e) {
            if (terminal != null) {
                terminal.writer().println(YELLOW + "Warning: Could not load kompile sessions: " + e.getMessage() + RESET);
            } else {
                System.err.println("Warning: Could not load kompile sessions: " + e.getMessage());
            }
        }

        // Load external agent conversations (skipping harvested duplicates)
        loadExternalConversations("claude-code", "claude");
        loadExternalConversations("opencode", "opencode");
        loadExternalConversations("codex", "codex");
        loadExternalConversations("qwen", "qwen");
        loadExternalConversations("gemini", "gemini");
        loadExternalConversations("pi", "pi");
        loadExternalConversations("agy", "agy");

        // Deduplicate by canonical source/session identity. For harvested Kompile wrappers,
        // use the underlying native ID so repeated harvests collapse deterministically.
        deduplicateConversations();

        // Sort by last modified (most recent first)
        allConversations.sort(Comparator.comparing(ConversationSummary::lastModifiedTimestamp).reversed());
        conversationsLoaded = true;
    }

    private ConversationSummary findConversationSummaryForExplicitId(String sessionId) {
        ConversationSummary listed = allConversations.stream()
                .filter(candidate -> candidate.sessionId().equals(sessionId))
                .findFirst()
                .orElse(null);
        if (listed != null || !ChatHistory.exists(sessionId)) {
            return listed;
        }

        ChatHistory.ConversationSummary stored = ChatHistory.listResumableConversations().stream()
                .filter(candidate -> candidate.sessionId().equals(sessionId))
                .findFirst()
                .orElse(null);
        if (stored == null) {
            return null;
        }
        String normalizedAgent = normalizeAgentName(stored.agent());
        String nativeId = resolveUnderlyingNativeSessionId(sessionId, normalizedAgent);
        String displayAgent = isStandardKompileChatSession(
                sessionId, "kompile", normalizedAgent, nativeId)
                ? "kompile" : normalizedAgent;
        return new ConversationSummary(
                stored.sessionId(),
                ai.kompile.cli.common.chat.sources.KompileTranscriptFormat.normalizeTitle(stored.title()),
                stored.started(),
                displayAgent,
                "kompile",
                formatDate(stored.lastModified()),
                stored.lastModified(),
                -1,
                stored.workingDirectory());
    }

    /**
     * Remove duplicates using provider-owned session identities. Provider-native rows win over
     * Kompile wrappers so the title, UUID, and transcript metadata match the provider's picker.
     * Legacy synthetic wrappers that predate native-ID harvesting are collapsed only when there is
     * one uniquely closest native session for the same agent in a tight completion-time window.
     */
    private void deduplicateConversations() {
        List<ConversationSummary> unique = deduplicateConversations(allConversations, nativeSessionIds);
        allConversations.clear();
        allConversations.addAll(unique);
    }

    static List<ConversationSummary> deduplicateConversations(
            List<ConversationSummary> conversations,
            Map<String, String> nativeSessionIds) {
        Map<String, ConversationSummary> unique = new LinkedHashMap<>();
        for (ConversationSummary conversation : conversations) {
            String nativeId = "kompile".equals(conversation.source())
                    ? nativeSessionIds.get(conversation.sessionId())
                    : conversation.sessionId();
            String key = nativeId == null || nativeId.isBlank()
                    ? conversationKey(conversation)
                    : "native\u0000" + conversation.agent() + "\u0000" + nativeId;
            ConversationSummary previous = unique.get(key);
            if (previous == null || preferConversation(conversation, previous)) {
                unique.put(key, conversation);
            }
        }

        List<ConversationSummary> canonical = new ArrayList<>(unique.values());
        Set<String> redundantLegacyWrappers = new HashSet<>();
        for (ConversationSummary conversation : canonical) {
            if (isLegacySyntheticWrapper(conversation, nativeSessionIds)
                    && hasUniqueNearbyNativeSession(conversation, canonical)) {
                redundantLegacyWrappers.add(conversationKey(conversation));
            }
        }
        canonical.removeIf(conversation -> redundantLegacyWrappers.contains(conversationKey(conversation)));
        return canonical;
    }

    private static boolean preferConversation(
            ConversationSummary candidate,
            ConversationSummary previous) {
        boolean candidateNative = !"kompile".equals(candidate.source());
        boolean previousNative = !"kompile".equals(previous.source());
        if (candidateNative != previousNative) {
            return candidateNative;
        }
        return candidate.lastModifiedTimestamp() > previous.lastModifiedTimestamp();
    }

    private static boolean isLegacySyntheticWrapper(
            ConversationSummary conversation,
            Map<String, String> nativeSessionIds) {
        String nativeSessionId = nativeSessionIds.get(conversation.sessionId());
        if (!"kompile".equals(conversation.source())
                || (nativeSessionId != null && !nativeSessionId.isBlank())
                || isStandardKompileChatSession(conversation.sessionId(), conversation.source(),
                conversation.agent(), nativeSessionId)) {
            return false;
        }
        return isSyntheticWrapperId(conversation.sessionId());
    }

    private static boolean hasUniqueNearbyNativeSession(
            ConversationSummary wrapper,
            List<ConversationSummary> conversations) {
        if (wrapper.lastModifiedTimestamp() <= 0) {
            return false;
        }

        long closestDelta = Long.MAX_VALUE;
        int closestCount = 0;
        for (ConversationSummary candidate : conversations) {
            if ("kompile".equals(candidate.source())
                    || !Objects.equals(wrapper.agent(), candidate.agent())
                    || candidate.lastModifiedTimestamp() <= 0) {
                continue;
            }
            long delta = Math.abs(wrapper.lastModifiedTimestamp() - candidate.lastModifiedTimestamp());
            if (delta > LEGACY_WRAPPER_DEDUP_WINDOW_MILLIS) {
                continue;
            }
            if (delta < closestDelta) {
                closestDelta = delta;
                closestCount = 1;
            } else if (delta == closestDelta) {
                closestCount++;
            }
        }
        return closestCount == 1;
    }

    private static String conversationKey(ConversationSummary conversation) {
        return conversation.source() + "\u0000" + conversation.sessionId();
    }

    static boolean isProviderBackedSyntheticWrapper(String sessionId, String normalizedAgent) {
        if (!isSyntheticWrapperId(sessionId)) {
            return false;
        }
        return switch (normalizedAgent) {
            case "claude", "codex", "gemini", "opencode", "qwen", "pi", "agy" -> true;
            default -> false;
        };
    }

    private static boolean isSyntheticWrapperId(String sessionId) {
        if (sessionId == null) {
            return false;
        }
        String normalized = sessionId.toLowerCase(Locale.ROOT);
        return normalized.startsWith("emulated-")
                || normalized.startsWith("passthrough-")
                || normalized.startsWith("managed-")
                || normalized.startsWith("enforcer-")
                || normalized.startsWith("cli-");
    }

    /**
     * Distinguish standard Kompile chat from passthrough wrappers. A native session
     * id describes the transport, not the harness: standard Claude chat records one
     * too. Prefer the session's saved chat mode; legacy transcripts use the Kompile
     * role and wrapper prefix to distinguish their harness.
     */
    public static boolean isStandardKompileChatSession(String sessionId, String source,
                                                        String agent, String nativeSessionId) {
        if (sessionId == null || !"kompile".equalsIgnoreCase(source)) {
            return false;
        }
        String normalizedSessionId = sessionId.trim().toLowerCase(Locale.ROOT);
        if (normalizedSessionId.isEmpty()
                || normalizedSessionId.contains("subagent-")
                || normalizedSessionId.startsWith("emulated-")
                || normalizedSessionId.startsWith("passthrough-")
                || normalizedSessionId.startsWith("managed-")
                || normalizedSessionId.startsWith("enforcer-")) {
            return false;
        }
        if (sessionId.matches("[A-Za-z0-9_-]+")) {
            var saved = ai.kompile.cli.main.chat.config.ChatConfig.loadSession(sessionId);
            if (saved != null) {
                return "standard".equalsIgnoreCase(saved.getChatMode());
            }
        }
        String normalizedAgent = agent == null ? "" : agent.trim().toLowerCase(Locale.ROOT);
        return switch (normalizedAgent) {
            case "claude", "codex", "gemini", "opencode", "qwen", "pi", "agy" -> false;
            default -> true;
        };
    }

    static boolean isResumableKompileSession(String sessionId) {
        return sessionId != null
                && !sessionId.toLowerCase(Locale.ROOT).contains("subagent-");
    }

    /**
     * Derive a title from legacy prompt content without clipping it.
     * Returns empty string if no usable title can be derived (callers use sessionId as fallback).
     */
    private String formatTitle(String title) {
        if (title == null || title.isEmpty()) return "";
        // Clean up leading whitespace, markdown headers, etc.
        String cleaned = title.trim();
        if (cleaned.startsWith("# ")) {
            cleaned = cleaned.substring(2);
        }
        // Strip XML/HTML tags (e.g. <command-message>loop</command-message> → loop)
        if (cleaned.contains("<")) {
            cleaned = cleaned.replaceAll("<[^>]+>", "").trim();
        }
        // If stripping tags left nothing, return empty
        if (cleaned.isEmpty()) return "";
        // For enforcer messages, extract the actual user prompt from after "## User Prompt"
        if (cleaned.startsWith("Enforcer-Controlled Task") || cleaned.startsWith("Enforcer Correction")) {
            int userPromptIdx = cleaned.indexOf("## User Prompt");
            if (userPromptIdx >= 0) {
                String afterHeader = cleaned.substring(userPromptIdx + "## User Prompt".length()).trim();
                // Skip blank lines
                if (!afterHeader.isEmpty()) {
                    // Take the first non-empty line
                    String[] lines = afterHeader.split("\\n");
                    for (String line : lines) {
                        String trimmed = line.trim();
                        if (!trimmed.isEmpty() && !trimmed.startsWith("##") &&
                                !trimmed.startsWith("Produce the response now")) {
                            cleaned = trimmed;
                            break;
                        }
                    }
                }
            }
        }
        // Strip system-prompt prefixes that aren't useful as titles
        if (cleaned.startsWith("[ENFORCER RULES]") || cleaned.startsWith("You are ")) {
            // Take a shorter snippet for system prompts
            int end = Math.min(cleaned.length(), 50);
            int sentenceEnd = cleaned.indexOf('.', 0);
            if (sentenceEnd > 0 && sentenceEnd < end) end = sentenceEnd;
            cleaned = cleaned.substring(0, end).trim();
        }
        // Take first line only for title
        int newlineIdx = cleaned.indexOf('\n');
        if (newlineIdx > 0) {
            cleaned = cleaned.substring(0, newlineIdx).trim();
        }
        return cleaned;
    }

    /**
     * Format a timestamp to a human-readable date.
     */
    private String formatDate(long timestampMs) {
        try {
            Instant instant = Instant.ofEpochMilli(timestampMs);
            ZonedDateTime zdt = instant.atZone(ZoneId.systemDefault());
            DateTimeFormatter fmt = DateTimeFormatter.ofPattern("MMM dd HH:mm");
            return zdt.format(fmt);
        } catch (Exception e) {
            return String.valueOf(timestampMs);
        }
    }

    /**
     * Normalize agent names to avoid duplicates (e.g., "claude" and "claude code" → "claude").
     */
    private String normalizeAgentName(String agent) {
        if (agent == null) return "unknown";
        String lower = agent.toLowerCase().trim();
        if (lower.contains("claude")) return "claude";
        if (lower.contains("codex")) return "codex";
        if (lower.contains("gemini")) return "gemini";
        if (lower.contains("qwen")) return "qwen";
        if (lower.contains("opencode") || lower.contains("open-code")) return "opencode";
        if (lower.equals("pi-cli") || lower.equals("pi") || lower.contains("pi-coding-agent")) return "pi";
        if (lower.equals("agy") || lower.contains("antigravity")) return "agy";
        return lower;
    }

    /**
     * Load conversations from an external agent source.
     * When localOnly is true, only loads sessions associated with the current working directory.
     * Does NOT read file contents for titles - uses placeholders instead for fast loading.
     */
    private void loadExternalConversations(String source, String agentName) {
        try {
            if (Set.of("claude-code", "opencode", "codex", "pi", "agy").contains(source)) {
                loadAdapterConversations(source, agentName);
                return;
            }

            String homeDir = System.getProperty("user.home");

            switch (source) {
                case "claude-code" -> {
                    Path claudeDir = Paths.get(homeDir, ".claude", "projects");
                    if (Files.isDirectory(claudeDir)) {
                        List<Path> projectDirsToScan;
                        if (localOnly) {
                            // Only scan project dirs that match the current working directory
                            projectDirsToScan = findMatchingClaudeProjectDirs(claudeDir, currentWorkingDir);
                        } else {
                            try (Stream<Path> dirs = Files.list(claudeDir)) {
                                projectDirsToScan = dirs.filter(Files::isDirectory).collect(Collectors.toList());
                            }
                        }
                        for (Path projectDir : projectDirsToScan) {
                            try (Stream<Path> sessionFiles = Files.list(projectDir)) {
                                sessionFiles.filter(p -> p.toString().endsWith(".jsonl"))
                                    .forEach(p -> {
                                        String id = p.getFileName().toString().replace(".jsonl", "");
                                        // Skip sessions already harvested into a kompile transcript
                                        if (harvestedExternalIds.contains(id)) return;
                                        try {
                                            long lastMod = Files.getLastModifiedTime(p).toMillis();
                                            sessionFilePaths.put(id, p);
                                            allConversations.add(new ConversationSummary(
                                                    id,
                                                    "", // empty = lazy load on demand
                                                    String.valueOf(lastMod),
                                                    agentName.toLowerCase(),
                                                    "claude-code",
                                                    formatDate(lastMod),
                                                    lastMod
                                            ));
                                        } catch (IOException ignored) {}
                                    });
                            } catch (IOException ignored) {}
                        }
                    }
                }
                case "codex" -> {
                    Path codexDir = Paths.get(homeDir, ".codex");
                    if (Files.isDirectory(codexDir)) {
                        try (Stream<Path> files = Files.walk(codexDir)) {
                            files.filter(p -> p.getFileName().toString().startsWith("rollout-") &&
                                            p.toString().endsWith(".jsonl"))
                                .forEach(p -> {
                                    // When localOnly, check cwd from session_meta
                                    if (localOnly && !codexSessionMatchesCwd(p, currentWorkingDir)) {
                                        return;
                                    }
                                    String id = readCodexSessionId(p);
                                    if (id == null || id.isBlank()) {
                                        return;
                                    }
                                    // Skip sessions already harvested into a kompile transcript
                                    String fileId = p.getFileName().toString().replace(".jsonl", "");
                                    if (harvestedExternalIds.contains(id) || harvestedExternalIds.contains(fileId)) return;
                                    try {
                                        long lastMod = Files.getLastModifiedTime(p).toMillis();
                                        sessionFilePaths.put(id, p);
                                        allConversations.add(new ConversationSummary(
                                                id,
                                                "",
                                                String.valueOf(lastMod),
                                                agentName.toLowerCase(),
                                                "codex",
                                                formatDate(lastMod),
                                                lastMod
                                        ));
                                    } catch (IOException ignored) {}
                                });
                        } catch (IOException ignored) {}
                    }
                }
                case "qwen" -> {
                    Path qwenDir = Paths.get(homeDir, ".qwen", "projects");
                    if (Files.isDirectory(qwenDir)) {
                        if (localOnly) {
                            // Qwen uses same path encoding as Claude Code
                            List<Path> matchingDirs = findMatchingClaudeProjectDirs(qwenDir, currentWorkingDir);
                            for (Path projDir : matchingDirs) {
                                Path chatsDir = projDir.resolve("chats");
                                if (Files.isDirectory(chatsDir)) {
                                    loadQwenChatsDir(chatsDir, agentName);
                                }
                            }
                        } else {
                            try (Stream<Path> projectDirs = Files.walk(qwenDir, 4)) {
                                projectDirs.filter(p -> p.toString().endsWith("chats") && Files.isDirectory(p))
                                    .forEach(chatsDir -> loadQwenChatsDir(chatsDir, agentName));
                            } catch (IOException ignored) {}
                        }
                    }
                }
                case "opencode" -> {
                    Path sessionDir = Paths.get(homeDir, ".local", "share", "opencode", "storage", "session");
                    if (Files.isDirectory(sessionDir)) {
                        try (Stream<Path> projectDirs = Files.list(sessionDir)) {
                            projectDirs.filter(Files::isDirectory).forEach(projDir -> {
                                try (Stream<Path> sessionFiles = Files.list(projDir)) {
                                    sessionFiles.filter(p -> p.toString().endsWith(".json"))
                                        .forEach(p -> {
                                            // When localOnly, check directory field from JSON
                                            if (localOnly && !openCodeSessionMatchesCwd(p, currentWorkingDir)) {
                                                return;
                                            }
                                            String id = p.getFileName().toString().replace(".json", "");
                                            // Skip sessions already harvested into a kompile transcript
                                            if (harvestedExternalIds.contains(id)) return;
                                            try {
                                                long lastMod = Files.getLastModifiedTime(p).toMillis();
                                                sessionFilePaths.put(id, p);
                                                allConversations.add(new ConversationSummary(
                                                        id,
                                                        "",
                                                        String.valueOf(lastMod),
                                                        agentName.toLowerCase(),
                                                        "opencode",
                                                        formatDate(lastMod),
                                                        lastMod
                                                ));
                                            } catch (IOException ignored) {}
                                        });
                                } catch (IOException ignored) {}
                            });
                        }
                    }
                }
                case "gemini" -> {
                    Path geminiDir = Paths.get(homeDir, ".gemini");
                    if (Files.isDirectory(geminiDir)) {
                        Path tmpDir = geminiDir.resolve("tmp");
                        if (Files.isDirectory(tmpDir)) {
                            List<Path> projectDirsToScan;
                            if (localOnly) {
                                // Gemini uses SHA256(path) as project directory name
                                String hash = HashUtils.sha256Hex(currentWorkingDir);
                                Path matchDir = tmpDir.resolve(hash);
                                projectDirsToScan = Files.isDirectory(matchDir)
                                        ? List.of(matchDir) : List.of();
                            } else {
                                try (Stream<Path> dirs = Files.list(tmpDir)) {
                                    projectDirsToScan = dirs.filter(Files::isDirectory)
                                            .filter(pd -> !pd.getFileName().toString().equals("bin"))
                                            .collect(Collectors.toList());
                                }
                            }
                            for (Path projDir : projectDirsToScan) {
                                Path chatsDir = projDir.resolve("chats");
                                if (Files.isDirectory(chatsDir)) {
                                    try (Stream<Path> sessionFiles = Files.list(chatsDir)) {
                                        sessionFiles.filter(p -> p.toString().endsWith(".json"))
                                            .forEach(p -> {
                                                String id = readGeminiSessionId(p);
                                                if (id == null || id.isBlank()) {
                                                    return;
                                                }
                                                // Skip sessions already harvested into a kompile transcript
                                                String fileId = p.getFileName().toString().replaceFirst("\\.(json|jsonl)$", "");
                                                if (harvestedExternalIds.contains(id) || harvestedExternalIds.contains(fileId)) return;
                                                try {
                                                    long lastMod = Files.getLastModifiedTime(p).toMillis();
                                                    sessionFilePaths.put(id, p);
                                                    allConversations.add(new ConversationSummary(
                                                            id,
                                                            "",
                                                            String.valueOf(lastMod),
                                                            agentName.toLowerCase(),
                                                            "gemini",
                                                            formatDate(lastMod),
                                                            lastMod
                                                    ));
                                                } catch (IOException ignored) {}
                                            });
                                    } catch (IOException ignored) {}
                                }
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            // Silently skip sources that fail
        }
    }

    /**
     * Load provider-native resume entries through the same adapters used by transcript imports.
     * This keeps native titles, canonical IDs, and root-session filtering consistent everywhere.
     */
    private void loadAdapterConversations(String source, String agentName) throws IOException {
        Optional<ChatSourceAdapter> optionalAdapter = ChatSourceRegistry.getInstance().find(source);
        if (optionalAdapter.isEmpty()) {
            return;
        }

        ChatSourceAdapter adapter = optionalAdapter.get();
        boolean nativeLocalScope = localOnly && adapter.isWorkingDirectoryScopeAuthoritative();
        List<ChatSessionSummary> sessions = localOnly
                ? adapter.list(Path.of(currentWorkingDir))
                : adapter.list();
        for (ChatSessionSummary summary : sessions) {
            String sessionId = summary.sessionId();
            if (sessionId == null || sessionId.isBlank()) {
                continue;
            }

            String workingDirectory = summary.workingDirectory();
            if ((workingDirectory == null || workingDirectory.isBlank()) && localOnly) {
                try {
                    workingDirectory = adapter.resolveWorkingDirectory(sessionId)
                            .map(Path::toString)
                            .orElse(null);
                } catch (Exception ignore) {
                }
            }
            if (localOnly && !nativeLocalScope
                    && !cwdMatches(workingDirectory, currentWorkingDir)) {
                continue;
            }

            long modified = summary.lastModifiedMillis();
            String title = summary.title() == null ? "" : summary.title().trim();
            allConversations.add(new ConversationSummary(
                    sessionId,
                    title,
                    String.valueOf(modified),
                    agentName.toLowerCase(Locale.ROOT),
                    source,
                    formatDate(modified),
                    modified,
                    summary.messageCount(),
                    workingDirectory));
        }
    }

    /**
     * Lazy-load title from file only when needed (e.g., when viewing or resuming).
     * Uses cached file paths from enumeration for O(1) lookup instead of re-walking directories.
     * Returns the formatted title or falls back to the session ID.
     */
    private String loadTitleForConversation(String sessionId, String source) {
        try {
            Path filePath = sessionFilePaths.get(sessionId);
            if (filePath != null && Files.exists(filePath)) {
                return extractFirstLineFromFile(filePath, source);
            }
        } catch (Exception ignored) {}
        return ""; // empty = display code will fall back to sessionId
    }

    /**
     * Read the first user message from an external conversation file to use as a title.
     * Streams line-by-line to avoid loading entire files into memory (sessions can be 100MB+).
     * Stops scanning after MAX_SCAN_LINES since the first user message is always near the top.
     */
    private String extractFirstLineFromFile(Path filePath, String source) {
        final int MAX_SCAN_LINES = 100;
        try {
            // Gemini uses a single JSON object, not JSONL — stream-parse to find first user message
            if ("gemini".equals(source)) {
                JsonNode root = MAPPER.readTree(filePath.toFile());
                JsonNode messages = root.path("messages");
                if (messages.isArray()) {
                    for (JsonNode msg : messages) {
                        String type = msg.path("type").asText("");
                        if ("user".equals(type)) {
                            String text = msg.path("content").asText("");
                            if (!text.isEmpty()) {
                                return formatTitle(text);
                            }
                        }
                    }
                }
                return "";
            }

            // All other agents use JSONL — stream line-by-line, stop after finding first user message
            try (BufferedReader reader = Files.newBufferedReader(filePath, StandardCharsets.UTF_8)) {
                String line;
                int linesRead = 0;
                while ((line = reader.readLine()) != null && linesRead++ < MAX_SCAN_LINES) {
                    if (line.isBlank()) continue;
                    try {
                        JsonNode node = MAPPER.readTree(line);
                        String extracted = extractUserText(node, source);
                        if (extracted != null) {
                            return formatTitle(extracted);
                        }
                    } catch (Exception ignored) {}
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    /**
     * Extract user message text from a JSONL node based on the agent source format.
     * Returns the text if this node is a user message, null otherwise.
     */
    private String extractUserText(JsonNode node, String source) {
        switch (source) {
            case "claude-code" -> {
                if ("user".equals(node.path("type").asText(""))) {
                    JsonNode content = node.path("message").path("content");
                    if (content.isArray()) {
                        for (JsonNode block : content) {
                            String text = block.path("text").asText("");
                            // Skip Claude Code internal commands — not real user content
                            if (!text.isEmpty() && !text.startsWith("<local-command-")) return text;
                        }
                    } else if (content.isTextual()) {
                        String text = content.asText("");
                        if (!text.isEmpty() && !text.startsWith("<local-command-")) return text;
                    }
                }
            }
            case "codex" -> {
                if ("response_item".equals(node.path("type").asText(""))) {
                    if ("user".equals(node.path("payload").path("role").asText(""))) {
                        JsonNode arr = node.path("payload").path("content");
                        if (arr.isArray() && arr.size() > 0) {
                            String text = arr.get(0).path("text").asText("");
                            if (!text.isEmpty()) return text;
                        }
                    }
                }
            }
            case "qwen" -> {
                if ("user".equals(node.path("type").asText(""))) {
                    JsonNode parts = node.path("message").path("parts");
                    if (parts.isArray() && parts.size() > 0) {
                        String text = parts.get(0).path("text").asText("");
                        if (!text.isEmpty()) return text;
                    }
                }
            }
            case "opencode" -> {
                if ("user".equals(node.path("role").asText(""))) {
                    JsonNode arr = node.path("content");
                    if (arr.isArray() && arr.size() > 0) {
                        String text = arr.get(0).path("text").asText("");
                        if (!text.isEmpty()) return text;
                    }
                }
            }
            case "gemini" -> {
                if ("user".equals(node.path("type").asText(""))) {
                    String text = node.path("content").asText("");
                    if (!text.isEmpty()) return text;
                }
            }
        }
        return null;
    }

    /**
     * Apply current filters to the conversation list.
     */
    private void applyFilters() {
        filteredConversations = new ArrayList<>(allConversations);

        // Filter by agent (tab)
        if (!filterAgent.isEmpty()) {
            String agent = filterAgent.toLowerCase();
            filteredConversations = filteredConversations.stream()
                    .filter(c -> c.agent().toLowerCase().equals(agent))
                    .collect(Collectors.toList());
        }

        // If a search query is active, eagerly load titles for all tab-filtered conversations
        // that still have an empty title (lazy-loaded placeholders). Without this, external
        // conversations (claude-code, codex, qwen, gemini, opencode) would never match because
        // their titles are "" until loadTitlesForVisiblePage() runs — which is too late.
        // Uses parallel loading and O(1) index lookup for performance.
        if (!searchQuery.isEmpty()) {
            // Collect indices that need title loading
            List<Integer> needTitles = new ArrayList<>();
            for (int i = 0; i < filteredConversations.size(); i++) {
                ConversationSummary convo = filteredConversations.get(i);
                if (convo.title() != null && convo.title().isEmpty()) {
                    needTitles.add(i);
                }
            }

            if (!needTitles.isEmpty()) {
                // Build O(1) index for allConversations persistence
                Map<String, Integer> allConvoIndex = new HashMap<>();
                for (int j = 0; j < allConversations.size(); j++) {
                    allConvoIndex.put(conversationKey(allConversations.get(j)), j);
                }

                // Load titles in parallel (file path lookup is O(1) via sessionFilePaths cache)
                Map<Integer, String> loadedTitles = needTitles.parallelStream()
                        .collect(Collectors.toConcurrentMap(
                                i -> i,
                                i -> {
                                    ConversationSummary c = filteredConversations.get(i);
                                    return loadTitleForConversation(c.sessionId(), c.source());
                                }
                        ));

                // Apply loaded titles to both lists
                for (Map.Entry<Integer, String> entry : loadedTitles.entrySet()) {
                    int i = entry.getKey();
                    ConversationSummary convo = filteredConversations.get(i);
                ConversationSummary updated = convo.withTitle(entry.getValue());
                    filteredConversations.set(i, updated);
                    Integer allIdx = allConvoIndex.get(conversationKey(convo));
                    if (allIdx != null) {
                        allConversations.set(allIdx, updated);
                    }
                }
            }
        }

        // Filter by search query
        if (!searchQuery.isEmpty()) {
            String query = searchQuery.toLowerCase();
            filteredConversations = filteredConversations.stream()
                    .filter(c -> c.title().toLowerCase().contains(query) ||
                                 c.sessionId().toLowerCase().contains(query) ||
                                 c.agent().toLowerCase().contains(query))
                    .collect(Collectors.toList());
        }

        // Filter by source
        if (!filterSource.isEmpty()) {
            String source = filterSource.toLowerCase();
            filteredConversations = filteredConversations.stream()
                    .filter(c -> c.source().toLowerCase().contains(source))
                    .collect(Collectors.toList());
        }

        // Apply sorting
        applySorting();
    }

    /**
     * Apply current sort settings to filtered conversations.
     */
    private void applySorting() {
        Comparator<ConversationSummary> comparator;
        
        switch (sortField) {
            case "date":
                // Sort by lastModified timestamp
                comparator = (a, b) -> sortAscending ? 
                        Long.compare(a.lastModifiedTimestamp(), b.lastModifiedTimestamp()) : 
                        Long.compare(b.lastModifiedTimestamp(), a.lastModifiedTimestamp());
                break;
            case "title":
                comparator = (a, b) -> {
                    String titleA = a.title() != null && !a.title().isEmpty() ? a.title() : a.sessionId();
                    String titleB = b.title() != null && !b.title().isEmpty() ? b.title() : b.sessionId();
                    return sortAscending ? titleA.compareToIgnoreCase(titleB) : titleB.compareToIgnoreCase(titleA);
                };
                break;
            case "agent":
                comparator = (a, b) -> {
                    int cmp = sortAscending ? 
                            a.agent().compareToIgnoreCase(b.agent()) : 
                            b.agent().compareToIgnoreCase(a.agent());
                    if (cmp != 0) return cmp;
                    // Secondary sort by date (most recent first)
                    return Long.compare(b.lastModifiedTimestamp(), a.lastModifiedTimestamp());
                };
                break;
            default:
                comparator = Comparator.comparing(ConversationSummary::sessionId);
                break;
        }
        
        filteredConversations.sort(comparator);
    }

    /**
     * Return the numbered resume tabs. Kompile standard chat is a first-class
     * resume target, so its tab remains visible even when transcript discovery
     * returns no standard sessions yet.
     */
    static List<String> agentTabs(List<ConversationSummary> conversations) {
        SortedSet<String> agents = new TreeSet<>();
        agents.add(STANDARD_CHAT_AGENT);
        if (conversations != null) {
            conversations.stream()
                    .map(ConversationSummary::agent)
                    .filter(Objects::nonNull)
                    .filter(agent -> !ALL_AGENTS_TAB.equalsIgnoreCase(agent))
                    .forEach(agents::add);
        }
        List<String> ordered = new ArrayList<>(agents.size() + 1);
        ordered.add(ALL_AGENTS_TAB);
        ordered.addAll(agents);
        return List.copyOf(ordered);
    }

    static String agentTabLabel(String agent) {
        if (ALL_AGENTS_TAB.equalsIgnoreCase(agent)) {
            return ALL_AGENTS_TAB_LABEL;
        }
        return STANDARD_CHAT_AGENT.equalsIgnoreCase(agent)
                ? STANDARD_CHAT_TAB_LABEL
                : agent;
    }

    /**
     * Set the agent filter based on the current tab index.
     */
    private void setFilterForCurrentTab() {
        List<String> agents = agentTabs(allConversations);
        
        if (currentTab >= 0 && currentTab < agents.size()) {
            String selected = agents.get(currentTab);
            filterAgent = ALL_AGENTS_TAB.equalsIgnoreCase(selected) ? "" : selected;
        }
    }

    /**
     * Re-apply filters and load titles for the visible page.
     */
    private void refreshView() {
        applyFilters();
        refreshPageGeometry();
        syncPageWindow();
        loadTitlesForVisiblePage();
    }

    /**
     * Render the main view with tabs and conversation list.
     */
    private void renderMainView() {
        refreshPageGeometry();
        syncPageWindow();
        loadTitlesForVisiblePage();
        syncPageWindow();
        terminal.writer().print("\033[r\033[2J\033[H");
        printViewportLine(BOLD + CYAN + "Kompile Conversation Resume" + RESET);
        renderTabs();
        printViewportLine("Scope: " + (localOnly ? "local" : "all projects")
                + " | Sort: " + sortField + (sortAscending ? " asc" : " desc"));
        printViewportLine("Search: " + terminalSafe(searchQuery)
                + " | Agent: " + (filterAgent.isEmpty() ? ALL_AGENTS_TAB : terminalSafe(filterAgent))
                + " | Source: " + terminalSafe(filterSource));
        renderConversationList();
        renderPagination();
        printViewportLine(DIM + "next / prev / page <n> | search <text> | tab <n> | all/local" + RESET);
        printViewportLine(DIM + "resume / view / expand <row|id> | h help | q back" + RESET);
        terminal.writer().flush();
    }

    private int viewportHeight() {
        return terminal != null && terminal.getHeight() > 0 ? terminal.getHeight() : 24;
    }

    private int visiblePageSize = PAGE_SIZE;
    private int pageEndLimit = Integer.MAX_VALUE;
    private int renderedPageStart = 0;
    private int renderedPageEnd = 0;

    private int pageSize() {
        return visiblePageSize;
    }

    private int pageCount() {
        return Math.max(1, (filteredConversations.size() + pageSize() - 1) / pageSize());
    }

    private void refreshPageGeometry() {
        visiblePageSize = Math.max(1, Math.min(PAGE_SIZE, (viewportHeight() - 14) / 2));
        pageStart = filteredConversations.isEmpty()
                ? 0
                : Math.max(0, Math.min(pageStart, filteredConversations.size() - 1));
        if (pageEndLimit <= pageStart) {
            pageEndLimit = Integer.MAX_VALUE;
        }
    }

    private int effectivePageEnd() {
        int naturalEnd = Math.min(pageEndLimit, Math.min(pageStart + pageSize(), filteredConversations.size()));
        int remaining = Math.max(1, viewportHeight() - 14);
        int end = pageStart;
        while (end < naturalEnd) {
            int rows = conversationRowCount(filteredConversations.get(end));
            // Always show one complete title. Oversized titles use native terminal
            // scrollback (mouse tracking is disabled here), never silent truncation.
            if (end > pageStart && rows > remaining) break;
            remaining -= rows;
            end++;
        }
        return end;
    }

    private int wrappedRows(String text) {
        int width = terminal.getWidth() > 0 ? terminal.getWidth() : 80;
        return Math.max(1, new org.jline.utils.AttributedString(terminalSafe(text))
                .columnSplitLength(Math.max(1, width - 1)).size());
    }

    private Optional<TranscriptLogScope.LockOwner> activeOwnerFor(ConversationSummary conversation) {
        if (conversation == null || !"kompile".equals(conversation.source())) {
            return Optional.empty();
        }
        return activeOwnerCache.computeIfAbsent(conversation.sessionId(), TranscriptLogScope::findActiveOwner);
    }

    private int conversationRowCount(ConversationSummary conversation) {
        String liveBadge = activeOwnerFor(conversation)
                .map(owner -> "  " + owner.badge())
                .orElse("");
        return wrappedRows("  ▸99 " + java.util.Objects.toString(conversation.title(), "session"))
                + wrappedRows("      " + wizardSessionIdentifier(conversation.sessionId(),
                        nativeSessionIds.get(conversation.sessionId())) + "  " + conversation.agent()
                        + "  " + conversation.lastModified() + liveBadge);
    }

    private void syncPageWindow() {
        int naturalEnd = Math.min(pageStart + pageSize(), filteredConversations.size());
        if (pageEndLimit >= naturalEnd) {
            pageEndLimit = Integer.MAX_VALUE;
        }
        renderedPageStart = pageStart;
        renderedPageEnd = effectivePageEnd();
    }

    private void resetPage() {
        pageStart = 0;
        pageEndLimit = Integer.MAX_VALUE;
        renderedPageStart = 0;
        renderedPageEnd = 0;
    }

    private void printViewportLine(String text) {
        int width = terminal.getWidth() > 0 ? terminal.getWidth() : 80;
        var line = org.jline.utils.AttributedString.fromAnsi(
                text.replace('\n', ' ').replace('\r', ' ').replace('\t', ' '));
        for (var row : line.columnSplitLength(Math.max(1, width - 1))) {
            terminal.writer().println(row.toAnsi());
        }
    }

    /**
     * Render tab bar for different agent groups with numbered selection.
     */
    private void renderTabs() {
        List<String> agents = agentTabs(allConversations);
        StringBuilder tabs = new StringBuilder();
        int tabIndex = 0;
        for (String agent : agents) {
            String displayLabel = terminalSafe(agentTabLabel(agent));
            String tabLabel = displayLabel.length() > 14
                    ? displayLabel.substring(0, 14)
                    : displayLabel;
            if (tabIndex == currentTab) {
                tabs.append(BOLD).append(GREEN).append(" [").append(tabIndex + 1).append(" ")
                        .append(tabLabel).append("]").append(RESET).append(" ");
            } else {
                tabs.append(DIM).append(tabIndex + 1).append(" ").append(tabLabel).append("  ").append(RESET);
            }
            tabIndex++;
        }
        printViewportLine(tabs.toString());
    }

    /**
     * Render the current page of conversations.
     * Lazily loads titles for external conversations on the visible page only.
     */
    private void renderConversationList() {
        int start = renderedPageStart;
        int end = renderedPageEnd;

        if (start >= filteredConversations.size()) {
            printViewportLine(YELLOW + "  No conversations to display." + RESET);
            return;
        }

        printViewportLine(BOLD + "  # Title / Session ID / Agent / Date" + RESET);
        printViewportLine(DIM + "  " + "─".repeat(Math.max(1, (terminal.getWidth() > 0 ? terminal.getWidth() : 80) - 3)) + RESET);

        int listRows = 0;
        for (int i = start; i < end; i++) listRows += conversationRowCount(filteredConversations.get(i));
        int detailBudget = Math.max(0, viewportHeight() - 14 - listRows);

        for (int i = start; i < end; i++) {
            ConversationSummary conversation = filteredConversations.get(i);
            int number = i - start + 1;
            String key = conversationKey(conversation);
            boolean expanded = expandedConversationKeys.contains(key);
            String title = conversation.title() == null || conversation.title().isBlank()
                    ? conversation.agent() + " session"
                    : conversation.title();
            String marker = expanded ? "▾" : "▸";
            String color = number % 2 == 0 ? WHITE : DIM;

            String liveBadge = activeOwnerFor(conversation)
                    .map(owner -> "  " + YELLOW + terminalSafe(owner.badge()) + RESET)
                    .orElse("");
            printViewportLine(color + String.format("  %s%2d %s", marker, number, terminalSafe(title)) + RESET);
            printViewportLine(DIM + "      " + wizardSessionIdentifier(
                    conversation.sessionId(), nativeSessionIds.get(conversation.sessionId()))
                    + "  " + terminalSafe(conversation.agent()) + "  "
                    + terminalSafe(conversation.lastModified()) + RESET + liveBadge);

            if (expanded && detailBudget > 0) {
                detailBudget -= renderExpandedConversation(conversation, detailBudget);
            }
        }
    }

    private void toggleConversationExpansion(String selection) {
        ConversationSummary conversation = resolveConversationSummary(selection);
        if (conversation == null) {
            terminal.writer().println(RED + "Invalid selection — use a visible row number or session ID." + RESET);
            terminal.writer().flush();
            return;
        }

        String key = conversationKey(conversation);
        if (!expandedConversationKeys.remove(key)) {
            expandedConversationKeys.add(key);
        }
    }

    private ConversationSummary resolveConversationSummary(String selection) {
        try {
            int displayNumber = Integer.parseInt(selection);
            int index = renderedPageStart + displayNumber - 1;
            if (displayNumber > 0 && index >= renderedPageStart && index < renderedPageEnd) {
                return filteredConversations.get(index);
            }
            return null;
        } catch (NumberFormatException ignore) {
        }

        ConversationSummary exact = findUniqueIdentifierMatch(
                filteredConversations, selection, IdentifierMatch.EXACT);
        return exact != null
                ? exact
                : findUniqueIdentifierMatch(
                        filteredConversations, selection, IdentifierMatch.PREFIX);
    }

    private int renderExpandedConversation(ConversationSummary conversation, int budget) {
        String displayId = displaySessionIdentifier(conversation);
        List<String> details = new ArrayList<>(expandedMetadataLines(
                displayId,
                conversation.sessionId(),
                conversation.source(),
                conversation.messageCount(),
                conversation.workingDirectory()));

        List<String> preview = previewCache.computeIfAbsent(
                conversationKey(conversation),
                ignored -> loadConversationPreview(conversation));
        details.addAll(preview);
        int count = Math.min(details.size(), budget);
        for (int i = 0; i < count; i++) {
            String line = i == count - 1 && details.size() > budget
                    ? "… use view <row> for the full conversation" : details.get(i);
            printViewportLine(DIM + "       " + terminalSafe(line) + RESET);
        }
        return count;
    }

    static List<String> expandedMetadataLines(
            String displayId,
            String transcriptId,
            String source,
            int messageCount,
            String workingDirectory) {
        String identifier = displayId == null || displayId.isBlank() ? "unknown" : displayId;
        String count = messageCount < 0 ? "unknown" : Integer.toString(messageCount);
        String directory = workingDirectory == null || workingDirectory.isBlank()
                ? "unknown"
                : workingDirectory;
        String sourceName = source == null || source.isBlank() ? "unknown" : source;

        List<String> lines = new ArrayList<>();
        lines.add("Session ID / UUID: " + identifier);
        if (transcriptId != null
                && !transcriptId.isBlank()
                && !Objects.equals(identifier, transcriptId)) {
            lines.add("Kompile transcript ID: " + transcriptId);
        }
        lines.add("Source: " + sourceName
                + "  ·  Messages: " + count
                + "  ·  Working directory: " + directory);
        return List.copyOf(lines);
    }

    private List<String> loadConversationPreview(ConversationSummary summary) {
        try {
            List<ChatHistory.Turn> turns;
            if ("kompile".equals(summary.source())) {
                turns = reader.readKompileSession(summary.sessionId());
            } else {
                turns = reader.readExternalSession(summary.source(), summary.sessionId());
            }

            List<String> preview = new ArrayList<>();
            for (ChatHistory.Turn turn : turns) {
                if (turn == null || turn.content() == null || turn.content().isBlank()) {
                    continue;
                }
                String role = turn.role() == null ? "message" : turn.role().toLowerCase(Locale.ROOT);
                if (!"user".equals(role) && !"assistant".equals(role)) {
                    continue;
                }
                String content = turn.content().replaceAll("\\s+", " ").trim();
                preview.add(role + ": " + truncateColumn(content, 104));
                if (preview.size() == 3) {
                    break;
                }
            }
            return preview.isEmpty() ? List.of("(no user/assistant preview available)") : preview;
        } catch (Exception e) {
            return List.of("(preview unavailable: " + truncateColumn(
                    e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), 88) + ")");
        }
    }

    private String displaySessionIdentifier(ConversationSummary conversation) {
        return nativeSessionIds.getOrDefault(conversation.sessionId(), conversation.sessionId());
    }

    static String wizardSessionIdentifier(String transcriptId, String nativeSessionId) {
        String identifier = nativeSessionId == null || nativeSessionId.isBlank()
                ? transcriptId
                : nativeSessionId;
        return fitSessionIdentifier(identifier, 36);
    }

    static String fitSessionIdentifier(String sessionId, int width) {
        if (sessionId == null) {
            return "";
        }
        String safeSessionId = terminalSafe(sessionId);
        if (safeSessionId.length() <= width) {
            return safeSessionId;
        }
        if (width < 5) {
            return safeSessionId.substring(0, width);
        }
        int prefixLength = (width - 1) / 2;
        int suffixLength = width - prefixLength - 1;
        return safeSessionId.substring(0, prefixLength)
                + "…"
                + safeSessionId.substring(safeSessionId.length() - suffixLength);
    }

    private static String truncateColumn(String value, int width) {
        String safeValue = terminalSafe(value);
        if (safeValue.length() <= width) {
            return safeValue;
        }
        if (width <= 3) {
            return safeValue.substring(0, width);
        }
        return safeValue.substring(0, width - 3) + "...";
    }

    private static String terminalSafe(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder safe = new StringBuilder(value.length());
        value.codePoints().forEach(codePoint -> {
            if (codePoint == '\n' || codePoint == '\r' || codePoint == '\t') {
                safe.append(' ');
            } else if (!Character.isISOControl(codePoint)) {
                safe.appendCodePoint(codePoint);
            }
        });
        return safe.toString();
    }

    /**
     * Load titles for external conversations on the current visible page.
     * Called after filtering to populate titles for display.
     */
    private void loadTitlesForVisiblePage() {
        int start = pageStart;
        int end = effectivePageEnd();

        // Collect page items needing titles
        List<Integer> needTitles = new ArrayList<>();
        for (int i = start; i < end; i++) {
            ConversationSummary convo = filteredConversations.get(i);
            if (convo.title() != null && convo.title().isEmpty()) {
                needTitles.add(i);
            }
        }
        if (needTitles.isEmpty()) return;

        // Build O(1) index for allConversations persistence
        Map<String, Integer> allConvoIndex = new HashMap<>();
        for (int j = 0; j < allConversations.size(); j++) {
            allConvoIndex.put(conversationKey(allConversations.get(j)), j);
        }

        // Load titles (small batch — up to PAGE_SIZE items)
        for (int i : needTitles) {
            ConversationSummary convo = filteredConversations.get(i);
            String title = loadTitleForConversation(convo.sessionId(), convo.source());
            ConversationSummary updated = convo.withTitle(title);
            filteredConversations.set(i, updated);
            Integer allIdx = allConvoIndex.get(conversationKey(convo));
            if (allIdx != null) {
                allConversations.set(allIdx, updated);
            }
        }
    }

    /**
     * Render pagination controls.
     */
    private void renderPagination() {
        int totalPages = pageCount();
        int total = filteredConversations.size();
        if (total == 0 || (pageEndLimit == Integer.MAX_VALUE && renderedPageStart % pageSize() == 0)) {
            int currentPageNum = total == 0 ? 1 : renderedPageStart / pageSize() + 1;
            printViewportLine(DIM + String.format("  Page %d of %d (%d conversations)",
                    currentPageNum, totalPages, total) + RESET);
            return;
        }
        printViewportLine(DIM + String.format("  Showing %d-%d of %d conversations",
                renderedPageStart + 1, renderedPageEnd, total) + RESET);
    }

    /**
     * Switch to a different tab (agent group).
     * Expects 1-based display numbers to match the tab bar.
     */
    private void switchTab(String tabStr) {
        try {
            int displayNum = Integer.parseInt(tabStr);
            List<String> agents = agentTabs(allConversations);

            // Convert 1-based display number to 0-based index
            int tabIndex = displayNum - 1;

            if (tabIndex >= 0 && tabIndex < agents.size()) {
                String selected = agents.get(tabIndex);
                filterAgent = ALL_AGENTS_TAB.equalsIgnoreCase(selected) ? "" : selected;
                currentTab = tabIndex;
                resetPage();
                refreshView();
            } else {
                terminal.writer().println(RED + "Invalid tab number: " + displayNum + " (1-" + agents.size() + ")" + RESET);
            }
        } catch (NumberFormatException e) {
            terminal.writer().println(RED + "Invalid tab number: " + tabStr + RESET);
        }
    }

    /**
     * Handle filter commands.
     */
    private void handleFilter(String filterStr) {
        if (filterStr.startsWith("agent=")) {
            filterAgent = filterStr.substring(6);
        } else if (filterStr.startsWith("source=")) {
            filterSource = filterStr.substring(7);
        } else {
            terminal.writer().println(RED + "Unknown filter type. Use: agent=<name> or source=<name>" + RESET);
        }
        resetPage();
        refreshView();
    }

    /**
     * Handle sort commands.
     * Supported formats:
     *   sort date           - Sort by date descending (most recent first)
     *   sort date asc       - Sort by date ascending (oldest first)
     *   sort date desc      - Sort by date descending (most recent first)
     *   sort title          - Sort by title ascending (A-Z)
     *   sort title desc     - Sort by title descending (Z-A)
     *   sort agent          - Sort by agent name ascending
     *   sort agent desc     - Sort by agent name descending
     */
    private void handleSort(String sortStr) {
        String[] parts = sortStr.trim().split("\\s+", 2);
        String field = parts[0].toLowerCase();
        String direction = parts.length > 1 ? parts[1].toLowerCase() : "";

        switch (field) {
            case "date":
            case "time":
            case "modified":
                sortField = "date";
                sortAscending = direction.equals("asc");
                break;
            case "title":
            case "name":
                sortField = "title";
                sortAscending = !direction.equals("desc"); // default: asc for title
                break;
            case "agent":
            case "source":
                sortField = "agent";
                sortAscending = !direction.equals("desc"); // default: asc for agent
                break;
            default:
                terminal.writer().println(RED + "Unknown sort field: " + field + " (use: date, title, agent)" + RESET);
                terminal.writer().flush();
                return;
        }

        resetPage();
        refreshView();
    }

    /**
     * Clear all active filters.
     */
    private void clearFilters() {
        searchQuery = "";
        filterSource = "";
        currentTab = 0;
        sortField = "date";
        sortAscending = false;
        resetPage();
        setFilterForCurrentTab();
        refreshView();
    }

    /**
     * Navigate to a specific page number.
     */
    private void goToPage(String pageStr) {
        try {
            refreshPageGeometry();
            int pageNum = Integer.parseInt(pageStr);
            int totalPages = pageCount();
            
            if (pageNum < 1) {
                pageNum = 1;
            } else if (pageNum > totalPages) {
                pageNum = totalPages;
            }
            
            pageStart = (pageNum - 1) * pageSize();
            pageEndLimit = Integer.MAX_VALUE;
            syncPageWindow();
            loadTitlesForVisiblePage();
        } catch (NumberFormatException e) {
            terminal.writer().println(RED + "Invalid page number: " + pageStr + RESET);
            terminal.writer().flush();
        }
    }

    /**
     * Navigate to next page.
     */
    private void nextPage() {
        refreshPageGeometry();
        int nextStart = renderedPageEnd > renderedPageStart
                ? renderedPageEnd
                : Math.min(pageStart + pageSize(), filteredConversations.size());
        if (nextStart < filteredConversations.size()) {
            pageStart = nextStart;
            pageEndLimit = Integer.MAX_VALUE;
            syncPageWindow();
            loadTitlesForVisiblePage();
        }
    }

    /**
     * Navigate to previous page.
     */
    private void prevPage() {
        refreshPageGeometry();
        int currentStart = renderedPageStart > 0 ? renderedPageStart : pageStart;
        if (currentStart > 0) {
            // Fill backwards so wrapped titles cannot leave a gap before the current page.
            int start = currentStart;
            int remaining = Math.max(1, viewportHeight() - 14);
            while (start > 0 && currentStart - start < pageSize()) {
                int rows = conversationRowCount(filteredConversations.get(start - 1));
                if (start < currentStart && rows > remaining) break;
                remaining -= rows;
                start--;
            }
            pageStart = start;
            pageEndLimit = currentStart;
            syncPageWindow();
            loadTitlesForVisiblePage();
        }
    }

    /**
     * View a specific conversation transcript.
     */
    private void viewConversation(String sessionId) {
        try {
            terminal.writer().print("\033[2J"); terminal.writer().flush();
            terminal.writer().println(BOLD + CYAN + "Conversation: " + sessionId + RESET);
            terminal.writer().println(DIM + "─".repeat(80) + RESET);
            terminal.writer().println();

            // Try to load via the unified loader (supports kompile + all external sources)
            LoadedConversation conversation = null;
            try {
                conversation = loadConversation(sessionId);
            } catch (Exception ignored) {}

            if (conversation != null && conversation.turns() != null && !conversation.turns().isEmpty()) {
                // Format and display turns
                int lineCount = 0;
                int maxLines = 50;
                for (ChatHistory.Turn turn : conversation.turns()) {
                    if (lineCount >= maxLines) break;
                    String roleColor = "user".equals(turn.role()) ? GREEN : CYAN;
                    terminal.writer().println(roleColor + BOLD + turn.role().toUpperCase() + ":" + RESET);
                    String[] contentLines = turn.content().split("\n");
                    for (String line : contentLines) {
                        if (lineCount >= maxLines) break;
                        terminal.writer().println("  " + line);
                        lineCount++;
                    }
                    terminal.writer().println();
                    lineCount++;
                }
                if (lineCount >= maxLines) {
                    terminal.writer().println();
                    terminal.writer().println(DIM + "... (more content available, showing first " + maxLines + " lines)" + RESET);
                }
            } else {
                terminal.writer().println(YELLOW + "No transcript found for session: " + sessionId + RESET);
            }

            terminal.writer().println();
            terminal.writer().println(DIM + "Press Enter to continue..." + RESET);
            lineReader.readLine();
        } catch (Exception e) {
            terminal.writer().println(RED + "Error viewing conversation: " + e.getMessage() + RESET);
        }
    }

    /**
     * Get the path to a transcript file.
     */
    private static Path getTranscriptPath(String sessionId) {
        return Paths.get(System.getProperty("user.home"), ".kompile", "conversations", sessionId + ".txt");
    }

    /**
     * Migrate a conversation to a different format.
     */
    private void migrateConversation(String sessionId) {
        try {
            terminal.writer().println();
            terminal.writer().println(BOLD + MAGENTA + "Migrating conversation: " + sessionId + RESET);
            terminal.writer().println();

            // Ask for target format
            String format = lineReader.readLine("Target format (kompile/openai/anthropic/markdown/jsonl) [kompile]: ");
            if (format.isEmpty()) {
                format = "kompile";
            }

            // Load turns and format them
            List<ChatHistory.Turn> turns = reader.readKompileSession(sessionId);
            String migrated = ConversationFormatter.format(turns, format);
            
            if (migrated != null) {
                // Save migrated transcript
                Path outputPath = Paths.get(System.getProperty("user.home"), ".kompile", "conversations",
                        sessionId + "-migrated." + format);
                Files.writeString(outputPath, migrated);

                terminal.writer().println(GREEN + "✓ Conversation migrated to " + format + " format" + RESET);
                terminal.writer().println(DIM + "  Saved to: " + outputPath + RESET);
            } else {
                terminal.writer().println(RED + "✗ Migration failed" + RESET);
            }

            terminal.writer().println();
            terminal.writer().println(DIM + "Press Enter to continue..." + RESET);
            lineReader.readLine();
        } catch (Exception e) {
            terminal.writer().println(RED + "Error migrating conversation: " + e.getMessage() + RESET);
        }
    }

    /**
     * Resume a conversation with a designated agent via native session injection.
     * Shows a simple menu first: Resume, Migrate, or View.
     *
     * @param sessionId the source session to resume
     * @param selectedAgent the agent tab currently selected (used as default agent)
     * @param targetUuid optional UUID to use as the target session ID; if provided and the user
     *                   chooses option 1, the conversation is exported with this UUID directly
     */
    private void resumeConversation(String sessionId, String selectedAgent, String targetUuid) {
        try {
            // Find the conversation summary to get the source, and lazily load title
            String convoSource = "external";
            String convoAgent = "";
            String displayTitle = sessionId;
            ConversationSummary summary = findConversationSummaryForExplicitId(sessionId);
            if (summary != null) {
                convoSource = summary.source();
                convoAgent = summary.agent();
                if (summary.title() != null && !summary.title().isEmpty()) {
                    displayTitle = summary.title();
                } else {
                    // Lazy load title for external conversations
                    displayTitle = loadTitleForConversation(sessionId, convoSource);
                }
            }

            terminal.writer().println();
            terminal.writer().println(BOLD + GREEN + "Conversation: " + sessionId + RESET);
            terminal.writer().println(DIM + "  " + displayTitle + RESET);
            if ("kompile".equals(convoSource)) {
                Optional<TranscriptLogScope.LockOwner> liveOwner = TranscriptLogScope.findActiveOwner(sessionId);
                activeOwnerCache.put(sessionId, liveOwner);
                if (liveOwner.isPresent()) {
                    terminal.writer().println(YELLOW + "  ⚠ " + liveOwner.get().conflictMessage(sessionId) + RESET);
                }
            }
            terminal.writer().println();
            terminal.writer().println("What would you like to do?");
            terminal.writer().println("  " + CYAN + "1" + RESET + "  Resume normally (launch same agent, continue conversation)");
            terminal.writer().println("  " + CYAN + "2" + RESET + "  Resume with different agent (export & launch with another agent)");
            terminal.writer().println("  " + CYAN + "3" + RESET + "  Resume with specific UUID (specify the target session ID)");
            terminal.writer().println("  " + CYAN + "4" + RESET + "  Migrate to different format (export only, don't launch)");
            terminal.writer().println("  " + CYAN + "5" + RESET + "  View transcript");
            terminal.writer().println("  " + CYAN + "6" + RESET + "  Cancel");
            terminal.writer().println();

            String choice = lineReader.readLine("Choice [1-6]: ");

            if (choice == null || choice.trim().isEmpty() || choice.trim().equals("6")) {
                return; // Cancel - go back to main list
            }

            if (choice.trim().equals("5")) {
                viewConversation(sessionId);
                return;
            }

            if (choice.trim().equals("4")) {
                migrateConversation(sessionId);
                return;
            }

            LoadedConversation conversation = null;
            String loadError = null;
            try {
                conversation = loadConversation(sessionId);
            } catch (Exception e) {
                loadError = e.getMessage();
            }

            if (conversation == null || conversation.turns() == null || conversation.turns().isEmpty()) {
                if (loadError != null && !loadError.isBlank()) {
                    terminal.writer().println(DIM + "  [debug: " + loadError + "]" + RESET);
                }
                terminal.writer().println(RED + "✗ No transcript found for session: " + sessionId + RESET);
                terminal.writer().println(DIM + "Press Enter to continue..." + RESET);
                lineReader.readLine();
                return;
            }

            terminal.writer().println(GREEN + "✓ Loaded " + conversation.turns().size() + " turns from " + conversation.source() + RESET);
            terminal.writer().println();

            if (choice.trim().equals("1")) {
                String nativeSessionId = resolveUnderlyingNativeSessionId(sessionId, convoAgent);
                if (isStandardKompileChatSession(sessionId, conversation.source(),
                        convoAgent, nativeSessionId)) {
                    launchStandardChatResume(sessionId, conversation.workingDirectory());
                    return;
                }

                // Native/passthrough session: resume with the same underlying CLI agent.
                // For kompile-stored wrappers the original agent is recorded on the summary.
                String sourceAgent = "kompile".equals(conversation.source()) && isKnownAgent(convoAgent)
                        ? convoAgent
                        : determineAgentFromSource(conversation.source());
                String agent = (selectedAgent != null && !selectedAgent.isBlank())
                        ? selectedAgent
                        : sourceAgent;

                // Same agent → skip export, just launch with native resume flag
                if (targetUuid == null && sourceAgent.equals(agent)) {
                    terminal.writer().println(CYAN + "Resuming natively with " + agent + "..." + RESET);
                    terminal.writer().flush();
                    launchNativeResume(agent, sessionId, conversation.workingDirectory());
                } else {
                    // Cross-agent or explicit UUID override → export needed
                    if (targetUuid != null) {
                        terminal.writer().println(CYAN + "Resuming with " + agent + " using session " + targetUuid + "..." + RESET);
                    } else {
                        terminal.writer().println(CYAN + "Exporting and resuming with " + agent + "..." + RESET);
                    }
                    launchAgentWithSession(conversation, agent, targetUuid);
                }
                return;
            }

            if (choice.trim().equals("2")) {
                // Option 2: Resume with different agent
                String currentAgent = "kompile".equals(conversation.source()) && isKnownAgent(convoAgent)
                        ? convoAgent
                        : determineAgentFromSource(conversation.source());
                String agent = lineReader.readLine("Target agent (current: " + currentAgent + ") [claude]: ");
                if (agent.isEmpty()) {
                    agent = "claude";
                }
                terminal.writer().println(CYAN + "Exporting conversation to " + agent + " native format..." + RESET);
                launchAgentWithSession(conversation, agent, null);
                return;
            }

            if (choice.trim().equals("3")) {
                // Option 3: Resume with specific UUID
                String currentAgent = "kompile".equals(conversation.source()) && isKnownAgent(convoAgent)
                        ? convoAgent
                        : determineAgentFromSource(conversation.source());
                String agent = lineReader.readLine("Target agent (current: " + currentAgent + ") [claude]: ");
                if (agent.isEmpty()) {
                    agent = "claude";
                }
                String inputUuid = lineReader.readLine("Target session UUID: ");
                if (inputUuid == null || inputUuid.trim().isEmpty()) {
                    terminal.writer().println(YELLOW + "No UUID provided. Returning to main list." + RESET);
                    terminal.writer().flush();
                    return;
                }
                terminal.writer().println(CYAN + "Exporting conversation to " + agent + " with session " + inputUuid.trim() + "..." + RESET);
                launchAgentWithSession(conversation, agent, inputUuid.trim());
                return;
            }

            terminal.writer().println(YELLOW + "Invalid choice. Returning to main list." + RESET);
            terminal.writer().flush();
            try { Thread.sleep(1000); } catch (InterruptedException e) {}
        } catch (UserInterruptException e) {
            // User pressed Ctrl+C - return to main list quietly
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            try {
                terminal.writer().println(RED + "Error resuming conversation: " + msg + RESET);
                terminal.writer().flush();
            } catch (Exception ignored) {}
        }
    }

    /**
     * Determine the original agent from the conversation source.
     */
    private String determineAgentFromSource(String source) {
        switch (source) {
            case "claude-code":
            case "claude":
                return "claude";
            case "codex":
                return "codex";
            case "gemini":
                return "gemini";
            case "qwen":
                return "qwen";
            case "opencode":
                return "opencode";
            case "pi":
            case "pi-cli":
                return "pi";
            case "agy":
            case "antigravity":
                return "agy";
            default:
                return "claude";
        }
    }

    /**
     * True when the name is a concrete agent we know how to launch (as opposed to
     * "unknown" or a server-side model label recorded on old kompile sessions).
     */
    private boolean isKnownAgent(String agent) {
        if (agent == null) return false;
        return switch (agent) {
            case "claude", "codex", "gemini", "qwen", "opencode", "pi", "agy" -> true;
            default -> false;
        };
    }

    /**
     * Map a kompile-stored session ({@code passthrough-}/{@code emulated-} ids) to the
     * underlying agent's real session id. Returns null when the session never recorded
     * one (e.g. the transcript harvest failed), in which case native resume is impossible.
     */
    private String resolveUnderlyingNativeSessionId(String sessionId, String agent) {
        String cached = nativeSessionIds.get(sessionId);
        if (cached != null) return cached;
        return ChatHistory.resolveNativeSessionId(sessionId, agent);
    }

    /**
     * Best-effort lookup of the working directory the native session actually ran in,
     * so {@code claude --resume <id>} finds the session in its own project directory.
     */
    private Path resolveNativeWorkingDirectory(String agent, String nativeSessionId) {
        String source = switch (agent.toLowerCase()) {
            case "claude", "claude-code" -> "claude-code";
            case "codex" -> "codex";
            case "qwen" -> "qwen";
            case "opencode" -> "opencode";
            case "gemini" -> "gemini";
            case "pi", "pi-cli" -> "pi";
            case "agy", "antigravity" -> "agy";
            default -> null;
        };
        if (source == null) return null;
        try {
            return ConversationReader.resolveExternalWorkingDirectory(source, nativeSessionId);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Launch an agent with its native resume command — no export, no conversion.
     * Used when resuming a conversation back into the same agent that created it.
     * The session file already exists in the agent's native format.
     */
    private void launchNativeResume(String agent, String sessionId, Path workingDirectory) {
        boolean terminalClosed = false;
        Path injectedSettingsFile = null;
        try {
            Path effectiveWorkDir = workingDirectory != null
                    ? workingDirectory
                    : Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();

            // Kompile-stored sessions (passthrough-*/emulated-*) carry a synthetic id the
            // native agent knows nothing about. Resume with the harvested underlying agent
            // session id instead; if none was ever recorded, export into a fresh native
            // session rather than handing the agent an id it will reject.
            String nativeSessionId = sessionId;
            String nativeLaunchToken = sessionId;
            boolean nativeResumeCapable = switch (agent.toLowerCase()) {
                case "claude", "claude-code", "codex", "qwen", "opencode", "gemini", "pi", "pi-cli" -> true;
                default -> false;
            };
            boolean isAgyAgent = "agy".equalsIgnoreCase(agent) || "antigravity".equalsIgnoreCase(agent);
            if (isAgyAgent && ChatHistory.exists(sessionId)) {
                String resolved = resolveUnderlyingNativeSessionId(sessionId, "agy");
                if (resolved != null && !resolved.isBlank()) {
                    nativeSessionId = resolved;
                    terminal.writer().println(DIM + "  Underlying agy session: " + nativeSessionId + RESET);
                    Path nativeWorkDir = resolveNativeWorkingDirectory("agy", nativeSessionId);
                    if (nativeWorkDir != null) {
                        effectiveWorkDir = nativeWorkDir;
                    }
                } else {
                    LoadedConversation conv = loadConversation(sessionId);
                    launchKompileManagedResume(sessionId, conv);
                    return;
                }
            } else if (nativeResumeCapable && ChatHistory.exists(sessionId)) {
                String resolved = resolveUnderlyingNativeSessionId(sessionId, agent);
                if (resolved != null && !resolved.isBlank()) {
                    nativeSessionId = resolved;
                    terminal.writer().println(DIM + "  Underlying " + agent + " session: " + nativeSessionId + RESET);
                    // Resume in the directory the native session actually ran in — agents
                    // scope their session stores per project directory.
                    Path nativeWorkDir = resolveNativeWorkingDirectory(agent, nativeSessionId);
                    if (nativeWorkDir != null) {
                        effectiveWorkDir = nativeWorkDir;
                    }
                }

                // A Kompile transcript is the recovery source of truth. Probe the vendor's
                // own store first, then reconstruct only when the native record is absent.
                LoadedConversation conv = loadConversation(sessionId);
                NativeResumeCoordinator.Result ensured = NativeResumeCoordinator.ensure(
                        sessionId, agent, nativeSessionId, conv.turns(), agent, effectiveWorkDir);
                nativeSessionId = ensured.nativeSessionId();
                nativeLaunchToken = ensured.launchToken();
                effectiveWorkDir = ensured.workingDirectory();
                if (ensured.recreated()) {
                    terminal.writer().println(GREEN + "✓ Recreated missing native " + agent
                            + " session " + nativeSessionId + RESET);
                    terminal.writer().flush();
                }
            }

            // Build the native resume command for this agent
            List<String> agentCommand = new ArrayList<>();
            switch (agent.toLowerCase()) {
                case "claude", "claude-code" -> {
                    agentCommand.add("claude");
                    agentCommand.add("--resume");
                    agentCommand.add(nativeSessionId);
                }
                case "codex" -> {
                    agentCommand.add("codex");
                    agentCommand.add("resume");
                    agentCommand.add(nativeSessionId);
                    agentCommand.add("-C");
                    agentCommand.add(effectiveWorkDir.toString());
                }
                case "qwen" -> {
                    agentCommand.add("qwen");
                    agentCommand.add("--resume");
                    agentCommand.add(nativeSessionId);
                }
                case "opencode" -> {
                    agentCommand.add("opencode");
                    agentCommand.add("--session");
                    agentCommand.add(nativeSessionId);
                }
                case "pi", "pi-cli" -> {
                    agentCommand.add("pi");
                    agentCommand.add("--session");
                    agentCommand.add(nativeSessionId);
                }
                case "agy", "antigravity" -> {
                    agentCommand.add("agy");
                    agentCommand.add("--conversation");
                    agentCommand.add(nativeSessionId);
                    String appDataDir = new ai.kompile.cli.common.chat.sources.adapters.AgyAdapter()
                            .resolveAppDataDir(nativeSessionId).orElse(null);
                    if (appDataDir != null
                            && !appDataDir.isBlank()
                            && !ai.kompile.cli.common.agent.acp.AgyAppDataDirSupport.DEFAULT_CLI_APP_DATA_DIR.equals(appDataDir)
                            && ai.kompile.cli.common.agent.acp.AgyAppDataDirSupport.isSafeRelativeAppDataDir(appDataDir)) {
                        agentCommand.add(ai.kompile.cli.common.agent.acp.AgyAppDataDirSupport.APP_DATA_DIR_FLAG);
                        agentCommand.add(appDataDir);
                    }
                }
                case "gemini" -> {
                    agentCommand.add("gemini");
                    agentCommand.add("--resume");
                    agentCommand.add(nativeLaunchToken);
                }
                case "kompile" -> {
                    // "kompile" target: launch managed TUI with original source agent
                    LoadedConversation conv = loadConversation(sessionId);
                    launchKompileManagedResume(sessionId, conv);
                    return;
                }
                default -> {
                    terminal.writer().println(RED + "Unknown agent for native resume: " + agent + RESET);
                    terminal.writer().flush();
                    return;
                }
            }

            // OpenCode only supports --dangerously-skip-permissions on `opencode run`,
            // not on native TUI resume (`opencode --session <id>`).
            if (supportsNativeResumePermissionBypass(agent)) {
                ai.kompile.cli.main.chat.agent.AgentFlagOverrides.addPermissionBypassFlags(
                        agentCommand, agent, true, effectiveWorkDir);
            }

            // Configure MCP tools before launching. Codex, Claude Code, Qwen Code and OpenCode
            // receive invocation-local config so concurrent resumes never race through a shared file.
            String sseUrl = resolveResumeMcpSseUrl(agent);
            try {
                injectedSettingsFile = configureNativeResumeMcp(
                        agentCommand, effectiveWorkDir, agent, sseUrl);
            } catch (Exception e) {
                terminal.writer().println(YELLOW + "Warning: Could not configure MCP tools: " + e.getMessage() + RESET);
            }

            String mcpMode = mcpModeForResume(agent, sseUrl);
            terminal.writer().println(DIM + "  MCP: " + mcpMode + RESET);
            terminal.writer().println(DIM + "  Command: " + String.join(" ", agentCommand) + RESET);
            terminal.writer().println();
            terminal.writer().flush();

            // Close terminal and launch agent
            terminal.close();
            terminalClosed = true;

            ProcessBuilder pb = new ProcessBuilder(agentCommand);
            pb.directory(effectiveWorkDir.toFile());
            pb.inheritIO();
            McpToolInjection.applyLaunchEnvironment(pb.environment(), injectedSettingsFile);
            Process process = pb.start();

            boolean interrupted = false;
            int exitCode;
            try {
                exitCode = process.waitFor();
            } catch (InterruptedException ie) {
                // Ctrl+C hit the JVM thread — kill the subprocess
                interrupted = true;
                process.destroy();
                try { process.waitFor(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                if (process.isAlive()) process.destroyForcibly();
                exitCode = 130; // conventional SIGINT exit code
                Thread.currentThread().interrupt();
            } finally {
                // Always clean up MCP tools
                McpToolInjection.removeTools(injectedSettingsFile);
            }

            // Clean up terminal state after agent exits
            System.out.print("\033[0m");
            System.out.print("\033[?25h");
            System.out.println();
            System.out.println();
            System.out.flush();

            // Re-open terminal
            Terminal newTerminal = TerminalBuilder.builder().system(true).build();
            LineReader newLineReader = LineReaderBuilder.builder().terminal(newTerminal).build();
            this.terminal = newTerminal;
            this.lineReader = newLineReader;
            disableTerminalMouseTracking(newTerminal);
            terminalClosed = false;

            newTerminal.writer().println();
            if (interrupted) {
                newTerminal.writer().println(YELLOW + "Agent interrupted — returned to Kompile." + RESET);
            } else {
                newTerminal.writer().println(GREEN + "✓ Agent session completed (exit code: " + exitCode + ")" + RESET);
            }
            newTerminal.writer().println(DIM + "Press Enter to continue..." + RESET);
            newTerminal.writer().flush();
            try { newLineReader.readLine(); } catch (UserInterruptException | EndOfFileException ignored) {}
        } catch (UserInterruptException e) {
            // Ctrl+C before subprocess launched (during terminal input)
            if (terminalClosed) {
                restoreTerminalAfterLaunchFailure();
            }
        } catch (Exception e) {
            // Clean up MCP tools on error path too
            McpToolInjection.removeTools(injectedSettingsFile);

            String errorMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            boolean restored = !terminalClosed || restoreTerminalAfterLaunchFailure();
            if (restored) {
                terminal.writer().println(RED + "Error launching agent: " + errorMsg + RESET);
                terminal.writer().println(DIM + "Press Enter to continue..." + RESET);
                terminal.writer().flush();
                try { lineReader.readLine(); } catch (Exception ignored) {}
            } else {
                System.err.println("Error launching agent: " + errorMsg);
            }
        }
    }

    /** Resume a literal Kompile standard-chat transcript in the standard REPL. */
    private void launchStandardChatResume(String sessionId, Path workingDirectory) {
        boolean terminalClosed = false;
        try {
            // Check active lock ownership before tearing down the picker terminal so a live
            // session in another harness surfaces its exact PID/TTY immediately.
            Optional<TranscriptLogScope.LockOwner> activeOwner = TranscriptLogScope.findActiveOwner(sessionId);
            activeOwnerCache.put(sessionId, activeOwner);
            if (activeOwner.isPresent()) {
                throw new IllegalStateException(activeOwner.get().conflictMessage(sessionId));
            }
            // Resolve/refresh saved auth while the browser still owns its working TTY.
            // Missing/revoked pins must not tear down the picker just to fail in ChatCommand.
            var saved = ai.kompile.cli.main.chat.config.ChatConfig.loadSession(sessionId);
            if (saved != null) {
                saved.resolveRequestAuth();
                if (!saved.isValid()) {
                    throw new IllegalStateException("Saved chat configuration is incomplete. "
                            + "Run kompile auth login or kompile chat --setup, then retry.");
                }
            }
            terminal.writer().println(GREEN + "Resuming Kompile standard chat "
                    + sessionId + "..." + RESET);
            terminal.writer().flush();
            terminal.close();
            terminalClosed = true;

            List<String> args = new ArrayList<>(List.of(
                    "--resume", sessionId, "--mode", "standard"));
            if (workingDirectory != null) {
                args.add("--working-dir");
                args.add(workingDirectory.toString());
            }
            ByteArrayOutputStream capturedErr = new ByteArrayOutputStream();
            int exitCode = executeWithCapturedStderr(capturedErr, () ->
                    new picocli.CommandLine(new ai.kompile.cli.main.chat.ChatCommand())
                            .execute(args.toArray(String[]::new)));
            if (ai.kompile.cli.main.chat.SessionRestartLauncher.isRestartPending()) return;

            Terminal newTerminal = TerminalBuilder.builder().system(true).build();
            LineReader newLineReader = LineReaderBuilder.builder().terminal(newTerminal).build();
            this.terminal = newTerminal;
            this.lineReader = newLineReader;
            disableTerminalMouseTracking(newTerminal);
            terminalClosed = false;

            newTerminal.writer().println();
            if (exitCode == 0) {
                newTerminal.writer().println(GREEN + "✓ Standard chat ended" + RESET);
            } else {
                String detail = formatCapturedResumeFailure(capturedErr.toString(StandardCharsets.UTF_8));
                if (!detail.isEmpty()) {
                    for (String line : detail.split("\\R")) {
                        newTerminal.writer().println(RED + line + RESET);
                    }
                }
                newTerminal.writer().println(RED + "Standard chat could not continue (exit code: " + exitCode
                        + "). Returning to the resume browser." + RESET);
            }
            newTerminal.writer().println(DIM + "Press Enter to continue..." + RESET);
            newTerminal.writer().flush();
            try {
                newLineReader.readLine();
            } catch (UserInterruptException | EndOfFileException ignored) {
            }
        } catch (Exception e) {
            String errorMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            boolean restored = !terminalClosed || restoreTerminalAfterLaunchFailure();
            if (restored) {
                terminal.writer().println(RED + "Error resuming standard chat: " + errorMsg + RESET);
                terminal.writer().println(DIM + "Press Enter to return to the resume browser..." + RESET);
                terminal.writer().flush();
                try { lineReader.readLine(); } catch (UserInterruptException | EndOfFileException ignored) {}
            } else {
                System.err.println("Error resuming standard chat: " + errorMsg);
            }
        }
    }

    /**
     * Runs an in-process nested command while teeing {@link System#err} into a bounded
     * buffer so fatal startup diagnostics are not lost when the outer chat REPL has
     * installed a TUI notice sink on {@link TranscriptLogScope}.
     */
    static int executeWithCapturedStderr(ByteArrayOutputStream capture, IntSupplier action) {
        PrintStream previousErr = System.err;
        OutputStream tee = new BoundedCaptureTeeStream(previousErr, capture, 4096);
        PrintStream wrapped = new PrintStream(tee, true, StandardCharsets.UTF_8);
        System.setErr(wrapped);
        try {
            return action.getAsInt();
        } finally {
            wrapped.flush();
            System.setErr(previousErr);
        }
    }

    static String formatCapturedResumeFailure(String capturedStderr) {
        if (capturedStderr == null || capturedStderr.isBlank()) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        for (String raw : capturedStderr.split("\\R")) {
            String trimmed = raw.trim();
            if (!trimmed.isEmpty()) {
                lines.add(trimmed);
            }
        }
        if (lines.isEmpty()) {
            return "";
        }
        int start = Math.max(0, lines.size() - 6);
        return String.join("\n", lines.subList(start, lines.size()));
    }

    private static final class BoundedCaptureTeeStream extends OutputStream {
        private final OutputStream delegate;
        private final ByteArrayOutputStream capture;
        private final int maxBytes;

        private BoundedCaptureTeeStream(OutputStream delegate, ByteArrayOutputStream capture, int maxBytes) {
            this.delegate = delegate;
            this.capture = capture;
            this.maxBytes = maxBytes;
        }

        @Override
        public void write(int b) throws IOException {
            delegate.write(b);
            synchronized (capture) {
                if (capture.size() < maxBytes) {
                    capture.write(b);
                }
            }
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            delegate.write(b, off, len);
            synchronized (capture) {
                int remaining = maxBytes - capture.size();
                if (remaining > 0) {
                    capture.write(b, off, Math.min(len, remaining));
                }
            }
        }

        @Override
        public void flush() throws IOException {
            delegate.flush();
        }
    }

    /**
     * Launch the kompile managed TUI (EmulatedPassthroughCommand) with the original
     * source agent from the conversation. This is the "kompile" target: the agent
     * subprocess is wrapped by kompile's scroll-region UI with tool injection,
     * slash commands, and session management.
     */
    private void launchKompileManagedResume(String sessionId, LoadedConversation conversation) {
        boolean terminalClosed = false;
        try {
            String sourceAgent = determineAgentFromSource(conversation.source());
            Path effectiveWorkDir = conversation.workingDirectory() != null
                    ? conversation.workingDirectory()
                    : Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();

            terminal.writer().println(GREEN + "Launching kompile managed UI with " + sourceAgent + " agent..." + RESET);
            terminal.writer().flush();

            // Close the resume TUI terminal before launching the managed UI
            terminal.close();
            terminalClosed = true;

            // Launch EmulatedPassthroughCommand via picocli CommandLine.
            // --resume-session passes the native session ID so that:
            //   1. Prior turns are replayed visually in the scroll region
            //   2. The child agent process uses continuation flags (--continue,
            //      --resume, --session) from the very first message
            java.util.List<String> args = new java.util.ArrayList<>();
            args.add("--agent");
            args.add(sourceAgent);
            args.add("--resume-session");
            args.add(sessionId);
            args.add("--working-dir");
            args.add(effectiveWorkDir.toString());

            int exitCode = new picocli.CommandLine(
                    new ai.kompile.cli.main.chat.EmulatedPassthroughCommand())
                    .execute(args.toArray(new String[0]));
            if (ai.kompile.cli.main.chat.SessionRestartLauncher.isRestartPending()) return;

            // Re-open terminal after managed UI exits
            Terminal newTerminal = TerminalBuilder.builder().system(true).build();
            LineReader newLineReader = LineReaderBuilder.builder().terminal(newTerminal).build();
            this.terminal = newTerminal;
            this.lineReader = newLineReader;
            disableTerminalMouseTracking(newTerminal);
            terminalClosed = false;

            newTerminal.writer().println();
            newTerminal.writer().println(GREEN + "✓ Kompile managed session completed (exit code: " + exitCode + ")" + RESET);
            newTerminal.writer().println(DIM + "Press Enter to continue..." + RESET);
            newTerminal.writer().flush();
            try { newLineReader.readLine(); } catch (UserInterruptException | EndOfFileException ignored) {}
        } catch (UserInterruptException e) {
            if (terminalClosed) {
                restoreTerminalAfterLaunchFailure();
            }
        } catch (Exception e) {
            String errorMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            boolean restored = !terminalClosed || restoreTerminalAfterLaunchFailure();
            if (restored) {
                terminal.writer().println(RED + "Error launching kompile managed UI: " + errorMsg + RESET);
                terminal.writer().println(DIM + "Press Enter to continue..." + RESET);
                terminal.writer().flush();
                try { lineReader.readLine(); } catch (Exception ignored) {}
            } else {
                System.err.println("Error launching kompile managed UI: " + errorMsg);
            }
        }
    }

    /**
     * Export conversation and launch agent with native session resume.
     * Used for cross-agent resume (source != target) where format conversion is needed.
     *
     * @param conversation the loaded conversation to resume
     * @param agent the target agent to launch
     * @param targetSessionId optional UUID to use as the session ID for the exported conversation;
     *                        if null, a new UUID is generated
     */
    private void launchAgentWithSession(LoadedConversation conversation, String agent, String targetSessionId) {
        // "kompile" target means: launch the kompile managed TUI with the original source agent
        if ("kompile".equalsIgnoreCase(agent)) {
            launchKompileManagedResume(conversation.sessionId(), conversation);
            return;
        }

        boolean terminalClosed = false;
        Path injectedSettingsFile = null;
        try {
            // Export to agent's native format
            ConversationExporter.ExportResult exportResult;
            try {
                CrossAgentResumeCompactor.TargetBudget targetBudget =
                        CrossAgentResumeCompactor.targetBudget(
                                agent,
                                conversation.source(),
                                conversation.workingDirectory());
                CrossAgentResumeCompactor.Result compaction =
                        CrossAgentResumeCompactor.compactToFit(conversation.turns(), targetBudget);
                if (compaction.compacted()) {
                    terminal.writer().println(YELLOW + "Compacted transcript for target context: "
                            + compaction.tokensBefore() + " → " + compaction.tokensAfter()
                            + " tokens (" + compaction.summarizedTurns() + " older turns, "
                            + compaction.stages() + " stage" + (compaction.stages() == 1 ? "" : "s")
                            + ", model " + targetBudget.modelId() + ")" + RESET);
                }
                exportResult = ConversationExporter.exportToAgent(
                        compaction.turns(),
                        agent,
                        targetSessionId,
                        conversation.source(),
                        conversation.workingDirectory());
            } catch (Exception e) {
                terminal.writer().println(RED + "✗ Export failed: " + e.getMessage() + RESET);
                terminal.writer().println(DIM + "Press Enter to continue..." + RESET);
                lineReader.readLine();
                return;
            }

            terminal.writer().println(GREEN + "✓ Exported to " + agent + " native format" + RESET);
            terminal.writer().println(DIM + "  Session ID: " + exportResult.getSessionId() + RESET);
            terminal.writer().println(DIM + "  Saved to: " + exportResult.getSessionPath() + RESET);
            terminal.writer().println(DIM + "  Resume command: " + exportResult.getResumeCommand() + RESET);
            terminal.writer().println();
            terminal.writer().println(DIM + "Launching agent with native session resume..." + RESET);
            terminal.writer().println();
            terminal.writer().flush();

            // Track the CURRENT vendor on the source Kompile transcript: the next
            // resume (especially --agent auto) must land on the vendor the
            // conversation now lives in, not the one that created it.
            if ("kompile".equalsIgnoreCase(conversation.source())
                    && ChatHistory.exists(conversation.sessionId())) {
                try {
                    ChatHistory.recordAgent(conversation.sessionId(), agent);
                    ChatHistory.recordNativeSessionId(conversation.sessionId(), exportResult.getSessionId());
                } catch (Exception e) {
                    terminal.writer().println(YELLOW + "Warning: Could not record resumed agent: "
                            + e.getMessage() + RESET);
                }
            }

            // Inject MCP tools before launching. Codex uses stdio config here;
            // probing the HTTP app only slows the resume path and reports the wrong mode.
            Path agentWorkingDir = exportResult.getWorkingDirectory() != null
                    ? exportResult.getWorkingDirectory()
                    : Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
            String sseUrl = resolveResumeMcpSseUrl(agent);
            try {
                injectedSettingsFile = McpToolInjection.injectTools(
                        agentWorkingDir, agent, sseUrl);
            } catch (Exception e) {
                terminal.writer().println(YELLOW + "Warning: Could not inject MCP tools: " + e.getMessage() + RESET);
            }

            // Close terminal and launch agent with native resume
            terminal.close();
            terminalClosed = true;

            List<String> agentCommand = buildAgentResumeCommand(agent, exportResult, injectedSettingsFile);
            if (agentCommand.isEmpty()) {
                throw new IllegalArgumentException("Resume command is empty for agent: " + agent);
            }

            ProcessBuilder pb = new ProcessBuilder(agentCommand);
            if (exportResult.getWorkingDirectory() != null) {
                pb.directory(exportResult.getWorkingDirectory().toFile());
            }
            pb.inheritIO();
            McpToolInjection.applyLaunchEnvironment(pb.environment(), injectedSettingsFile);
            Process process = pb.start();

            boolean interrupted = false;
            int exitCode;
            try {
                exitCode = process.waitFor();
            } catch (InterruptedException ie) {
                // Ctrl+C hit the JVM thread — kill the subprocess
                interrupted = true;
                process.destroy();
                try { process.waitFor(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                if (process.isAlive()) process.destroyForcibly();
                exitCode = 130;
                Thread.currentThread().interrupt();
            } finally {
                // Always clean up MCP tools
                McpToolInjection.removeTools(injectedSettingsFile);
            }

            // Clean up terminal state after agent exits
            System.out.print("\033[0m"); // reset colors
            System.out.print("\033[?25h"); // show cursor
            System.out.println();
            System.out.println();
            System.out.flush();

            // Re-open terminal after agent exits and restore state
            Terminal newTerminal = TerminalBuilder.builder().system(true).build();
            LineReader newLineReader = LineReaderBuilder.builder().terminal(newTerminal).build();

            // Update our terminal and lineReader references for continued use
            this.terminal = newTerminal;
            this.lineReader = newLineReader;
            disableTerminalMouseTracking(newTerminal);
            terminalClosed = false;

            newTerminal.writer().println();
            if (interrupted) {
                newTerminal.writer().println(YELLOW + "Agent interrupted — returned to Kompile." + RESET);
            } else {
                newTerminal.writer().println(GREEN + "✓ Agent session completed (exit code: " + exitCode + ")" + RESET);
            }
            newTerminal.writer().println(DIM + "Press Enter to continue..." + RESET);
            newTerminal.writer().flush();
            try { newLineReader.readLine(); } catch (UserInterruptException | EndOfFileException ignored) {}
        } catch (UserInterruptException e) {
            // Ctrl+C before subprocess launched (during terminal input)
            if (terminalClosed) {
                restoreTerminalAfterLaunchFailure();
            }
        } catch (Exception e) {
            // Clean up MCP tools on error path too
            McpToolInjection.removeTools(injectedSettingsFile);

            String errorMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            boolean restored = !terminalClosed || restoreTerminalAfterLaunchFailure();
            if (restored) {
                terminal.writer().println(RED + "Error launching agent: " + errorMsg + RESET);
                terminal.writer().println(DIM + "Press Enter to continue..." + RESET);
                terminal.writer().flush();
                try {
                    lineReader.readLine();
                } catch (Exception ignored) {
                    // Best effort only after terminal recovery.
                }
            } else {
                System.err.println("Error launching agent: " + errorMsg);
            }
        }
    }

    private boolean restoreTerminalAfterLaunchFailure() {
        try {
            System.out.print("\033[0m");
            System.out.print("\033[?25h");
            System.out.println();
            System.out.flush();
        } catch (Exception ignored) {
            // Best effort only.
        }

        try {
            Terminal newTerminal = TerminalBuilder.builder().system(true).build();
            LineReader newLineReader = LineReaderBuilder.builder().terminal(newTerminal).build();
            this.terminal = newTerminal;
            this.lineReader = newLineReader;
            disableTerminalMouseTracking(newTerminal);
            return true;
        } catch (IOException ioException) {
            return false;
        }
    }

    private LoadedConversation loadConversation(String sessionId) throws IOException {
        Path defaultWorkingDirectory = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();

        // First, check if this is a known kompile session (file exists)
        boolean kompileSessionExists = ChatHistory.exists(sessionId);
        try {
            List<ChatHistory.Turn> turns = reader.readKompileSession(sessionId);
            if (turns != null && !turns.isEmpty()) {
                Path workingDirectory = ChatHistory.resolveWorkingDirectory(sessionId)
                        .orElse(defaultWorkingDirectory);
                return new LoadedConversation(sessionId, turns, "kompile", workingDirectory);
            }
        } catch (Exception ignored) {
            // Fall through to external sources only if not a known kompile session.
        }

        // If the kompile session file exists but had no parseable turns (e.g., passthrough
        // session where transcript harvest failed), don't fall through to external sources
        // which would produce confusing errors like "Gemini session not found".
        if (kompileSessionExists) {
            throw new IOException("Session transcript is empty (transcript harvest may have failed): " + sessionId);
        }

        IOException lastError = null;
        for (String source : List.of("claude-code", "codex", "qwen", "opencode", "gemini", "pi", "agy")) {
            try {
                List<ChatHistory.Turn> turns = reader.readExternalSession(source, sessionId);
                if (turns == null || turns.isEmpty()) {
                    continue;
                }
                Path workingDirectory = ConversationReader.resolveExternalWorkingDirectory(source, sessionId);
                if (workingDirectory == null) {
                    throw new IOException("Could not resolve working directory for " + source + " session: " + sessionId);
                }
                return new LoadedConversation(sessionId, turns, source, workingDirectory);
            } catch (Exception e) {
                lastError = e instanceof IOException ioException
                        ? ioException
                        : new IOException(e.getMessage(), e);
            }
        }

        if (lastError != null) {
            throw lastError;
        }
        throw new IOException("No transcript found for session: " + sessionId);
    }

    private String readCodexSessionId(Path file) {
        // Stream line-by-line instead of reading entire file (codex sessions can be 100MB+).
        // session_meta is always near the top, so stop after a few lines.
        try (BufferedReader br = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            int linesRead = 0;
            while ((line = br.readLine()) != null && linesRead++ < 10) {
                if (line.isBlank()) continue;
                JsonNode node = MAPPER.readTree(line);
                if ("session_meta".equals(node.path("type").asText(""))) {
                    String id = node.path("payload").path("id").asText("");
                    if (!id.isBlank()) {
                        return id;
                    }
                }
            }
        } catch (Exception ignored) {
            // Fall through to filename-based fallback.
        }

        String fileName = file.getFileName().toString();
        if (fileName.startsWith("rollout-") && fileName.endsWith(".jsonl")) {
            String trimmed = fileName.substring("rollout-".length(), fileName.length() - ".jsonl".length());
            if (trimmed.length() > 20) {
                return trimmed.substring(20);
            }
            return trimmed;
        }
        return null;
    }

    private String readGeminiSessionId(Path file) {
        try {
            JsonNode root = MAPPER.readTree(file.toFile());
            String id = root.path("sessionId").asText("");
            if (!id.isBlank()) {
                return id;
            }
        } catch (Exception ignored) {
            // Fall through to filename-based fallback.
        }

        String fileName = file.getFileName().toString();
        if (fileName.startsWith("session-") && fileName.endsWith(".json")) {
            String trimmed = fileName.substring("session-".length(), fileName.length() - ".json".length());
            int lastDash = trimmed.lastIndexOf('-');
            if (lastDash >= 0 && lastDash < trimmed.length() - 1) {
                return trimmed.substring(lastDash + 1);
            }
            return trimmed;
        }
        return null;
    }

    private Path findGeminiSessionFile(Path geminiTmpDir, String sessionId) {
        if (!Files.isDirectory(geminiTmpDir)) {
            return null;
        }

        try (Stream<Path> projectDirs = Files.list(geminiTmpDir)) {
            for (Path file : projectDirs
                    .filter(Files::isDirectory)
                    .filter(pd -> !pd.getFileName().toString().equals("bin"))
                    .flatMap(pd -> {
                        Path chatsDir = pd.resolve("chats");
                        if (Files.isDirectory(chatsDir)) {
                            try {
                                return Files.list(chatsDir);
                            } catch (IOException e) {
                                return Stream.empty();
                            }
                        }
                        return Stream.empty();
                    })
                    .filter(p -> p.toString().endsWith(".json"))
                    .toList()) {
                String storedId = readGeminiSessionId(file);
                if (storedId != null &&
                        (storedId.equals(sessionId) || storedId.startsWith(sessionId) || sessionId.startsWith(storedId))) {
                    return file;
                }
            }
        } catch (Exception ignored) {
            return null;
        }

        return null;
    }

    // ─── Directory-matching helpers for local-only filtering ───────────────

    /**
     * Find Claude/Qwen project directories that match the current working directory.
     * These agents encode the path by replacing '/' with '-'.
     * Matches the exact path, parent paths, and child paths.
     */
    private List<Path> findMatchingClaudeProjectDirs(Path projectsRoot, String cwd) {
        if (!Files.isDirectory(projectsRoot)) return List.of();
        String normalized = cwd.replace("\\", "/");
        String encodedCwd = normalized.replace("/", "-");
        List<Path> matches = new ArrayList<>();

        try (Stream<Path> dirs = Files.list(projectsRoot)) {
            dirs.filter(Files::isDirectory).forEach(dir -> {
                String name = dir.getFileName().toString();
                if (!name.startsWith("-")) return;
                // Decode: -home-user-project -> /home/user/project
                // (hyphens in actual dir names cause ambiguity, but this matches
                //  the same logic used by Claude/Qwen for encoding)
                String decoded = "/" + name.substring(1).replace("-", "/");
                // Match: same dir, child dir, or parent dir
                if (normalized.equals(decoded)
                        || normalized.startsWith(decoded + "/")
                        || decoded.startsWith(normalized + "/")
                        || name.equals(encodedCwd)) {
                    matches.add(dir);
                }
            });
        } catch (IOException ignored) {}
        return matches;
    }

    /**
     * Check if a Codex session file's working directory matches the current cwd.
     * Reads only the first line (session_meta) for the cwd field.
     */
    private boolean codexSessionMatchesCwd(Path file, String cwd) {
        try (BufferedReader br = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line = br.readLine();
            if (line != null && !line.isBlank()) {
                JsonNode node = MAPPER.readTree(line);
                if ("session_meta".equals(node.path("type").asText(""))) {
                    String sessionCwd = node.path("payload").path("cwd").asText("");
                    return cwdMatches(sessionCwd, cwd);
                }
            }
        } catch (Exception ignored) {}
        // If we can't determine cwd, include it (conservative)
        return !localOnly;
    }

    /**
     * Check if an OpenCode session file's directory matches the current cwd.
     * Reads the "directory" field from the JSON.
     */
    private boolean openCodeSessionMatchesCwd(Path file, String cwd) {
        try {
            JsonNode root = MAPPER.readTree(file.toFile());
            String dir = root.path("directory").asText("");
            return cwdMatches(dir, cwd);
        } catch (Exception ignored) {}
        return !localOnly;
    }

    /**
     * Check if a session's cwd matches the current working directory.
     * Matches exact path, parent, or child relationships.
     */
    private boolean cwdMatches(String sessionCwd, String cwd) {
        if (sessionCwd == null || sessionCwd.isBlank()) return false;
        String normSession = sessionCwd.replace("\\", "/");
        String normCwd = cwd.replace("\\", "/");
        return normCwd.equals(normSession)
                || normCwd.startsWith(normSession + "/")
                || normSession.startsWith(normCwd + "/");
    }

    /**
     * Load sessions from a Qwen chats directory.
     */
    private void loadQwenChatsDir(Path chatsDir, String agentName) {
        try (Stream<Path> sessionFiles = Files.list(chatsDir)) {
            sessionFiles.filter(p -> p.toString().endsWith(".jsonl"))
                .forEach(p -> {
                    String id = p.getFileName().toString().replace(".jsonl", "");
                    // Skip sessions already harvested into a kompile transcript
                    if (harvestedExternalIds.contains(id)) return;
                    try {
                        long lastMod = Files.getLastModifiedTime(p).toMillis();
                        sessionFilePaths.put(id, p);
                        allConversations.add(new ConversationSummary(
                                id,
                                "",
                                String.valueOf(lastMod),
                                agentName.toLowerCase(),
                                "qwen",
                                formatDate(lastMod),
                                lastMod
                        ));
                    } catch (IOException ignored) {}
                });
        } catch (IOException ignored) {}
    }

    /**
     * Run search with parameters.
     */
    private ToolResult runSearch(JsonNode params) {
        String query = params.has("query") ? params.get("query").asText() : "";
        String agent = params.has("agent") ? params.get("agent").asText() : "";
        String source = params.has("source") ? params.get("source").asText() : "";
        String scope = params.has("scope") ? params.get("scope").asText("").trim().toLowerCase(Locale.ROOT) : "";
        boolean effectiveLocalOnly = "all".equals(scope)
                ? false
                : ("local".equals(scope) ? true : localOnly);

        if (!conversationsLoaded || loadedLocalOnly != effectiveLocalOnly) {
            loadAllConversations(effectiveLocalOnly);
        }
        searchQuery = query;
        filterAgent = agent;
        filterSource = source;
        applyFilters();

        ObjectMapper om = JsonUtils.standardMapper();
        ObjectNode result = om.createObjectNode();
        result.put("count", filteredConversations.size());
        result.put("hint", "Use the 'index' number with resume/view/migrate actions as session_id (e.g. session_id='1')");
        var array = result.putArray("conversations");
        for (int i = 0; i < filteredConversations.size(); i++) {
            ConversationSummary convo = filteredConversations.get(i);
            ObjectNode convoNode = array.addObject();
            convoNode.put("index", i + 1); // 1-based index for easy reference
            convoNode.put("session_id", convo.sessionId());
            convoNode.put("title", convo.title());
            convoNode.put("agent", convo.agent());
            convoNode.put("source", convo.source());
            boolean standardChat = isStandardKompileChatSession(
                    convo.sessionId(), convo.source(), convo.agent(),
                    nativeSessionIds.get(convo.sessionId()));
            convoNode.put("session_type", standardChat
                    ? "standard_chat"
                    : ("kompile".equals(convo.source()) ? "managed_chat" : "provider_chat"));
            if (standardChat) {
                convoNode.put("resume_target", "kompile");
                convoNode.put("resume_command",
                        "kompile chat --resume " + convo.sessionId() + " --mode standard");
            }
            convoNode.put("last_modified", convo.lastModified());
            if (convo.messageCount() >= 0) {
                convoNode.put("message_count", convo.messageCount());
            }
            if (convo.workingDirectory() != null && !convo.workingDirectory().isBlank()) {
                convoNode.put("working_directory", convo.workingDirectory());
            }
            // Kompile session ids (passthrough-*/emulated-*) only name the local
            // transcript — surface the underlying agent's real session id for callers
            // that resume via the agent's own CLI.
            String nativeId = nativeSessionIds.get(convo.sessionId());
            if (!standardChat && nativeId != null) {
                convoNode.put("native_session_id", nativeId);
            }
        }

        return ToolResult.success("Search results", result.toString());
    }

    /**
     * Run migration with parameters.
     */
    private ToolResult runMigrate(JsonNode params) {
        String sessionIdInput = params.has("session_id") ? params.get("session_id").asText() : "";
        String format = params.has("output_format") ? params.get("output_format").asText() : "kompile";

        if (sessionIdInput.isEmpty()) {
            return ToolResult.error("session_id is required for migrate action");
        }

        // Resolve numeric index to actual session ID from previous search results
        String sessionId = resolveSessionIdFromSearchResults(sessionIdInput);
        if (sessionId == null) {
            return ToolResult.error("Invalid session reference '" + sessionIdInput +
                    "'. If using a numeric index, run a search first to populate results. " +
                    "Otherwise, provide the full session UUID.");
        }

        try {
            List<ChatHistory.Turn> turns = reader.readKompileSession(sessionId);
            String migrated = ConversationFormatter.format(turns, format);
            
            if (migrated != null) {
                Path outputPath = Paths.get(System.getProperty("user.home"), ".kompile", "conversations",
                        sessionId + "-migrated." + format);
                Files.writeString(outputPath, migrated);

                ObjectMapper om = JsonUtils.standardMapper();
                ObjectNode result = om.createObjectNode();
                result.put("session_id", sessionId);
                result.put("format", format);
                result.put("output_path", outputPath.toString());
                return ToolResult.success("Migration complete", result.toString());
            } else {
                return ToolResult.error("Failed to migrate conversation");
            }
        } catch (Exception e) {
            return ToolResult.error("Migration error: " + e.getMessage());
        }
    }

    /**
     * Run resume with parameters.
     * <p>
     * In MCP stdio context, we cannot launch an interactive process since stdout
     * is the JSON-RPC pipe. Instead, we export the conversation as structured JSON
     * so the calling agent can incorporate it into its context.
     */
    private ToolResult runResume(JsonNode params) {
        String sessionIdInput = params.has("session_id") ? params.get("session_id").asText() : "";
        String requestedAgent = params.has("target_agent") ? params.get("target_agent").asText() : "";
        String targetSessionId = params.has("target_session_id") ? params.get("target_session_id").asText() : null;
        boolean compact = params.has("compact") && params.get("compact").asBoolean(false);
        int compactRecentTurns = params.has("compact_recent_turns") ? params.get("compact_recent_turns").asInt(2) : 2;
        int compactMaxChars = params.has("compact_max_chars") ? params.get("compact_max_chars").asInt(10000) : 10000;

        if (sessionIdInput.isEmpty()) {
            return ToolResult.error("session_id is required for resume action");
        }

        // Resolve numeric index to actual session ID from previous search results
        String sessionId = resolveSessionIdFromSearchResults(sessionIdInput);
        if (sessionId == null) {
            return ToolResult.error("Invalid session reference '" + sessionIdInput +
                    "'. If using a numeric index, run a search first to populate results. " +
                    "Otherwise, provide the full session UUID.");
        }

        return resumeOne(sessionId, requestedAgent, targetSessionId, compact,
                compactRecentTurns, compactMaxChars);
    }

    /**
     * Produce the resume payload for exactly one session. Shared by the
     * single-session 'resume' action and the batch 'resume_all' action so both
     * return the same shape.
     */
    private ToolResult resumeOne(String sessionId, String requestedAgent, String targetSessionId,
                                 boolean compact, int compactRecentTurns, int compactMaxChars) {
        try {
            LoadedConversation conversation = loadConversation(sessionId);
            ConversationSummary listedConversation =
                    findConversationSummaryForExplicitId(sessionId);
            String nativeId = "kompile".equals(conversation.source())
                    ? resolveUnderlyingNativeSessionId(
                            sessionId, listedConversation == null ? null : listedConversation.agent())
                    : null;
            boolean standardChat = listedConversation != null
                    && isStandardKompileChatSession(
                    listedConversation.sessionId(), listedConversation.source(),
                    listedConversation.agent(), nativeId);
            String defaultAgent = standardChat ? "kompile"
                    : (listedConversation != null
                    && listedConversation.agent() != null
                    && !listedConversation.agent().isBlank()
                    && !"unknown".equalsIgnoreCase(listedConversation.agent())
                    ? listedConversation.agent() : "claude");
            String agent = requestedAgent == null || requestedAgent.isBlank()
                    || "auto".equalsIgnoreCase(requestedAgent)
                    ? defaultAgent
                    : requestedAgent;

            // Export conversation turns as structured JSON
            List<ChatHistory.Turn> turns = conversation.turns();
            int originalCount = turns.size();

            ObjectMapper om = JsonUtils.standardMapper();
            ObjectNode result = om.createObjectNode();
            result.put("session_id", sessionId);
            result.put("target_agent", agent);
            result.put("session_type", standardChat ? "standard_chat" : "provider_or_managed_chat");
            if (standardChat && "kompile".equalsIgnoreCase(agent)) {
                result.put("resume_mode", "standard");
                result.put("resume_command",
                        "kompile chat --resume " + sessionId + " --mode standard");
            }
            if (targetSessionId != null && !targetSessionId.isBlank()) {
                result.put("target_session_id", targetSessionId);
            }
            result.put("source", conversation.source());
            if (conversation.workingDirectory() != null) {
                result.put("working_directory", conversation.workingDirectory().toString());
            }
            // For kompile-stored sessions, also report the underlying agent's real
            // session id — the kompile id is invalid for native --resume/--session flags.
            // Agent hint is null: the target agent may differ from the agent that ran
            // the session, so normalize by id shape instead.
            if (!standardChat && "kompile".equals(conversation.source())) {
                if (nativeId != null && !nativeId.isBlank()) {
                    result.put("native_session_id", nativeId);
                    result.put("native_session_note",
                            "Use native_session_id (not session_id) when resuming with the agent's own resume flags.");
                }
            }
            result.put("original_message_count", originalCount);
            result.put("compact", compact);

            if (compact && originalCount > compactRecentTurns) {
                // Compact: summarize older turns into a single context block, keep recent turns verbatim
                List<ChatHistory.Turn> olderTurns = turns.subList(0, originalCount - compactRecentTurns);
                List<ChatHistory.Turn> recentTurns = turns.subList(originalCount - compactRecentTurns, originalCount);

                // Build compact summary from older turns
                StringBuilder summaryBuilder = new StringBuilder();
                summaryBuilder.append("=== compacted cross-agent resume context ===\n");
                int charCount = 0;
                for (ChatHistory.Turn t : olderTurns) {
                    String entry = t.role().toUpperCase() + ": " + t.content() + "\n";
                    if (charCount + entry.length() > compactMaxChars) break;
                    summaryBuilder.append(entry);
                    charCount += entry.length();
                }

                String summary = summaryBuilder.toString();
                int charsBefore = turns.stream().mapToInt(t -> t.content().length()).sum();

                // Build output turns: one summary turn + recent turns
                List<ChatHistory.Turn> compactedTurns = new ArrayList<>();
                compactedTurns.add(new ChatHistory.Turn("user", summary, null));
                compactedTurns.addAll(recentTurns);

                String conversationJson = ConversationFormatter.format(compactedTurns, "openai");
                int charsAfter = compactedTurns.stream().mapToInt(t -> t.content().length()).sum();

                result.put("compacted", true);
                result.put("message_count", compactedTurns.size());
                result.put("conversation_history", conversationJson);
                result.put("compact_chars_before", charsBefore);
                result.put("compact_chars_after", charsAfter);

                var turnsArray = result.putArray("turns");
                for (ChatHistory.Turn turn : compactedTurns) {
                    ObjectNode turnNode = turnsArray.addObject();
                    turnNode.put("role", turn.role());
                    turnNode.put("content", turn.content());
                }
            } else {
                String conversationJson = ConversationFormatter.format(turns, "openai");
                result.put("compacted", false);
                result.put("message_count", turns.size());
                result.put("conversation_history", conversationJson);

                var turnsArray = result.putArray("turns");
                for (ChatHistory.Turn turn : turns) {
                    ObjectNode turnNode = turnsArray.addObject();
                    turnNode.put("role", turn.role());
                    turnNode.put("content", turn.content());
                }
            }

            return ToolResult.success("Conversation exported for resume", result.toString());
        } catch (Exception e) {
            return ToolResult.error("Resume error: " + e.getMessage());
        }
    }

    /**
     * List the N most recent resumable sessions across all sources, newest first.
     * Default N comes from {@code ~/.kompile/config/resume.json} (10 unless changed
     * via {@code kompile resume-all --set-recent N}). Covers crashed sessions too —
     * a crashed kompile chat still wrote its transcript, and its registry entry is
     * flipped to exited via dead-PID refresh.
     */
    private ToolResult runRecent(JsonNode params) {
        int limit = params.has("limit") && params.get("limit").asInt(0) > 0
                ? params.get("limit").asInt()
                : ResumeConfig.load().getRecentSessions();

        refreshRecentSnapshot();

        ObjectMapper om = JsonUtils.standardMapper();
        ObjectNode result = om.createObjectNode();
        result.put("limit", limit);
        result.put("count", Math.min(limit, filteredConversations.size()));
        result.put("hint", "Pass session_id to the 'resume' action to restore one session, " +
                "or use 'resume_all' to restore every listed session in one call.");
        var array = result.putArray("conversations");
        for (int i = 0; i < filteredConversations.size() && i < limit; i++) {
            ConversationSummary convo = filteredConversations.get(i);
            ObjectNode convoNode = array.addObject();
            convoNode.put("index", i + 1);
            convoNode.put("session_id", convo.sessionId());
            convoNode.put("title", convo.title());
            convoNode.put("agent", convo.agent());
            convoNode.put("source", convo.source());
            boolean standardChat = isStandardKompileChatSession(
                    convo.sessionId(), convo.source(), convo.agent(),
                    nativeSessionIds.get(convo.sessionId()));
            convoNode.put("session_type", standardChat
                    ? "standard_chat"
                    : ("kompile".equals(convo.source()) ? "managed_chat" : "provider_chat"));
            if (standardChat) {
                convoNode.put("resume_target", "kompile");
                convoNode.put("resume_command",
                        "kompile chat --resume " + convo.sessionId() + " --mode standard");
            }
            convoNode.put("last_modified", convo.lastModified());
            if (convo.workingDirectory() != null && !convo.workingDirectory().isBlank()) {
                convoNode.put("working_directory", convo.workingDirectory());
            }
            String nativeId = nativeSessionIds.get(convo.sessionId());
            if (!standardChat && nativeId != null) {
                convoNode.put("native_session_id", nativeId);
            }
        }

        return ToolResult.success("Recent sessions", result.toString());
    }

    /**
     * Batch-restore the N most recent sessions in one call. Each entry carries the
     * same payload as the single-session 'resume' action (compacted by default so a
     * large batch stays bounded) — one round trip instead of N sequential calls.
     * A failing session reports an 'error' entry and never aborts the batch.
     */
    private ToolResult runResumeAll(JsonNode params) {
        int limit = params.has("limit") && params.get("limit").asInt(0) > 0
                ? params.get("limit").asInt()
                : ResumeConfig.load().getRecentSessions();
        String requestedAgent = params.has("target_agent") ? params.get("target_agent").asText() : "";
        boolean compact = !params.has("compact") || params.get("compact").asBoolean(true);
        int compactRecentTurns = params.has("compact_recent_turns") ? params.get("compact_recent_turns").asInt(2) : 2;
        int compactMaxChars = params.has("compact_max_chars") ? params.get("compact_max_chars").asInt(4000) : 4000;

        refreshRecentSnapshot();

        ObjectMapper om = JsonUtils.standardMapper();
        ObjectNode result = om.createObjectNode();
        result.put("limit", limit);
        result.put("compact", compact);
        result.put("hint", "Each entry matches the single-session 'resume' payload; " +
                "failed sessions report an 'error' field and never abort the batch.");

        var array = result.putArray("sessions");
        int restored = 0;
        int failed = 0;
        for (int i = 0; i < filteredConversations.size() && restored + failed < limit; i++) {
            ConversationSummary convo = filteredConversations.get(i);
            ToolResult one = resumeOne(convo.sessionId(), requestedAgent, null,
                    compact, compactRecentTurns, compactMaxChars);
            ObjectNode entry = array.addObject();
            entry.put("session_id", convo.sessionId());
            if (one.isError()) {
                failed++;
                entry.put("error", one.getOutput());
                continue;
            }
            restored++;
            try {
                entry.set("payload", om.readTree(one.getOutput()));
            } catch (Exception e) {
                entry.put("error", "Could not parse resume payload: " + e.getMessage());
            }
        }

        result.put("restored", restored);
        result.put("failed", failed);
        return ToolResult.success("Batch resume complete", result.toString());
    }

    /**
     * Repair the session registry after a bad/corrupt shutdown. With
     * {@code session_id}, force that one row back to resumable; without it,
     * repair every stuck row — abandoned {@code resume-all} claims and
     * dead-PID {@code running} rows. Genuinely live sessions are never touched.
     */
    private ToolResult runClearLocks(JsonNode params) {
        String sessionId = params.has("session_id") && !params.get("session_id").asText().isBlank()
                ? params.get("session_id").asText()
                : null;
        ObjectMapper om = JsonUtils.standardMapper();
        ObjectNode result = om.createObjectNode();
        try {
            if (sessionId != null) {
                boolean cleared = SessionRegistry.load().clearResumeLock(sessionId);
                result.put("session_id", sessionId);
                result.put("cleared", cleared);
                if (!cleared) {
                    result.put("hint", "No tracked session matches this ID; use action 'recent' to list IDs.");
                    return ToolResult.error(result.toString());
                }
            } else {
                result.put("repaired", SessionRegistry.load().clearAllResumeLocks());
                result.put("hint", "Live sessions are never force-unlocked; use session_id to target one.");
            }
            return ToolResult.success("Lock repair complete", result.toString());
        } catch (Exception e) {
            return ToolResult.error("Could not clear transcript locks: " + e.getMessage());
        }
    }

    private void refreshRecentSnapshot() {
        loadAllConversations(false);
        searchQuery = "";
        filterAgent = "";
        filterSource = "";
        sortField = "date";
        sortAscending = false;
        applyFilters();
    }

    /**
     * Run view with parameters.
     * Accepts a slug/customTitle alias in addition to a canonical UUID.
     */
    private ToolResult runView(JsonNode params) {
        String sessionIdInput = params.has("session_id") ? params.get("session_id").asText() : "";
        String source = params.has("source") ? params.get("source").asText() : "";

        if (sessionIdInput.isEmpty()) {
            return ToolResult.error("session_id is required for view action");
        }

        // Resolve alias (slug / customTitle) to canonical UUID when a source is given
        String sessionId = sessionIdInput;
        if (!source.isEmpty()) {
            try {
                String[] resolved = resolveClaudeCodeAlias(sessionIdInput, source);
                if (resolved != null) {
                    sessionId = resolved[0];
                }
            } catch (Exception ignored) {}
        }

        // Resolve numeric index to actual session ID from previous search results
        sessionId = resolveSessionIdFromSearchResults(sessionId);
        if (sessionId == null) {
            return ToolResult.error("Invalid session reference '" + sessionIdInput +
                    "'. If using a numeric index, run a search first to populate results. " +
                    "Otherwise, provide the full session UUID.");
        }

        // The canonical UUID to report in the result (may differ from the file lookup key)
        final String canonicalSessionId = sessionId;

        try {
            LoadedConversation conversation;
            try {
                conversation = loadConversation(sessionId);
            } catch (Exception primary) {
                // If loading by canonical UUID failed but we resolved from an alias,
                // the file may be stored under the original alias name (slug/customTitle).
                // Try loading by the original input (the slug filename) and report the UUID.
                if (!sessionIdInput.equals(sessionId)) {
                    conversation = loadConversation(sessionIdInput);
                } else {
                    throw primary;
                }
            }
            String transcript = ConversationFormatter.format(conversation.turns(), "kompile");
            ObjectMapper om = JsonUtils.standardMapper();
            ObjectNode result = om.createObjectNode();
            result.put("session_id", canonicalSessionId); // always report the canonical UUID
            result.put("source", conversation.source());
            result.put("transcript", transcript);
            result.put("message_count", conversation.turns().size());
            return ToolResult.success("Conversation transcript", result.toString());
        } catch (Exception e) {
            return ToolResult.error("View error: " + e.getMessage());
        }
    }

    /**
     * Run resolve action: resolve a slug, custom title, or partial session ID to the canonical UUID.
     * Scans the Claude Code JSONL files for sessionId, slug, and customTitle fields.
     * Returns JSON with resolved_session_id, matched_field, and matched_value.
     */
    private ToolResult runResolve(JsonNode params) {
        String sessionIdInput = params.has("session_id") ? params.get("session_id").asText() : "";
        String source = params.has("source") ? params.get("source").asText() : "claude-code";

        if (sessionIdInput.isEmpty()) {
            return ToolResult.error("session_id is required for resolve action");
        }

        try {
            String[] resolved = resolveClaudeCodeAlias(sessionIdInput, source);
            if (resolved != null) {
                ObjectMapper om = new ObjectMapper();
                ObjectNode result = om.createObjectNode();
                result.put("resolved_session_id", resolved[0]);
                result.put("matched_field", resolved[1]);
                result.put("matched_value", resolved[2]);
                return ToolResult.success("Alias resolved", result.toString());
            }
            return ToolResult.error("Could not resolve alias '" + sessionIdInput + "' to a canonical session ID");
        } catch (Exception e) {
            return ToolResult.error("Resolve error: " + e.getMessage());
        }
    }

    /**
     * Attempt to resolve a slug, customTitle, or agentName alias to its canonical session UUID
     * by scanning the JSONL files in the Claude Code projects directory.
     * Returns a 3-element array [canonicalUUID, matchedField, matchedValue], or null if not found.
     */
    private String[] resolveClaudeCodeAlias(String alias, String source) throws IOException {
        String homeDir = System.getProperty("user.home");
        Path projectsRoot;
        if ("claude-code".equals(source) || "claude".equals(source)) {
            projectsRoot = ai.kompile.cli.common.chat.sources.adapters.ClaudeCodeAdapter
                    .configDirectory(System.getenv(), Paths.get(homeDir))
                    .resolve("projects");
        } else {
            return null;
        }
        if (Files.isDirectory(projectsRoot)) {
            try (Stream<Path> projectDirs = Files.list(projectsRoot)) {
                for (Path projectDir : projectDirs.filter(Files::isDirectory).toList()) {
                    try (Stream<Path> jsonlFiles = Files.list(projectDir)) {
                        for (Path jsonlFile : jsonlFiles.filter(p -> p.toString().endsWith(".jsonl")).toList()) {
                            String fileName = jsonlFile.getFileName().toString().replace(".jsonl", "");
                            String[] result = scanJsonlForAlias(jsonlFile, alias, fileName);
                            if (result != null) return result;
                        }
                    } catch (IOException ignored) {}
                }
            } catch (IOException ignored) {}
        }
        // Also check Claude Desktop sessions registered through ClaudeCodeAdapter.
        Optional<ChatSourceAdapter> adapter = ChatSourceRegistry.getInstance().find("claude-code");
        if (adapter.isPresent()) {
            try {
                for (ChatSessionSummary summary : adapter.get().list()) {
                    if (summary == null || summary.sessionId() == null || summary.sessionId().isBlank()) continue;
                    if (alias.equals(summary.title())) {
                        return new String[]{summary.sessionId(), "alias", summary.title()};
                    }
                }
            } catch (IOException ignored) {}
        }
        return null;
    }

    /**
     * Scan a JSONL file to find if the alias matches a slug, customTitle, agentName, or file name
     * that is distinct from the canonical sessionId stored inside the file.
     * Returns [canonicalSessionId, matchedField, matchedValue] or null.
     */
    private String[] scanJsonlForAlias(Path jsonlFile, String alias, String fileName) {
        String canonicalSessionId = null;
        String matchedField = null;
        String matchedValue = null;

        try (BufferedReader br = Files.newBufferedReader(jsonlFile, StandardCharsets.UTF_8)) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isBlank()) continue;
                try {
                    JsonNode node = MAPPER.readTree(line);

                    // Track canonical sessionId (present on most entries)
                    String lineSessionId = node.path("sessionId").asText("");
                    if (!lineSessionId.isBlank() && canonicalSessionId == null) {
                        canonicalSessionId = lineSessionId;
                    }

                    // Check slug field
                    String slug = node.path("slug").asText("");
                    if (!slug.isBlank() && slug.equals(alias)) {
                        matchedField = "alias";
                        matchedValue = slug;
                    }

                    // Check customTitle field
                    String customTitle = node.path("customTitle").asText("");
                    if (!customTitle.isBlank() && customTitle.equals(alias)) {
                        matchedField = "alias";
                        matchedValue = customTitle;
                    }

                    // Check agentName field (Claude Code uses this for friendly names)
                    String agentName = node.path("agentName").asText("");
                    if (!agentName.isBlank() && agentName.equals(alias)) {
                        matchedField = "alias";
                        matchedValue = agentName;
                    }
                } catch (Exception ignored) {}
            }
        } catch (IOException ignored) {}

        // Also check: file name equals alias but sessionId inside differs
        if (matchedField == null && fileName.equals(alias) && canonicalSessionId != null
                && !canonicalSessionId.equals(alias)) {
            matchedField = "alias";
            matchedValue = fileName;
        }

        if (matchedField != null && canonicalSessionId != null && !canonicalSessionId.equals(alias)) {
            return new String[]{canonicalSessionId, matchedField, matchedValue};
        }
        return null;
    }

    /**
     * Build the agent resume command list from an export result.
     * For agents that use subcommands (like codex), permission bypass flags are
     * inserted BEFORE the subcommand so they are correctly positioned.
     * Returns the full command as a list suitable for ProcessBuilder.
     *
     * @param injectedSettingsFile the file {@code McpToolInjection.injectTools} returned,
     *                             or null when no tools were injected
     */
    private List<String> buildAgentResumeCommand(String agent, ConversationExporter.ExportResult exportResult,
                                                 Path injectedSettingsFile) {
        List<String> agentCommand = new ArrayList<>();
        String[] resumeParts = exportResult.getResumeCommand().split("\\s+");
        if (resumeParts.length == 0 || resumeParts[0].isEmpty()) {
            return agentCommand;
        }

        // Add executable
        agentCommand.add(resumeParts[0]);

        // Pi loads MCP support as an extension rather than from the working-directory
        // config alone, and Claude Code, Qwen Code and Codex read the config written for
        // this launch. Keep those arguments before --session/other resume args.
        try {
            agentCommand.addAll(McpToolInjection.commandLineOverrides(
                    exportResult.getWorkingDirectory() != null
                            ? exportResult.getWorkingDirectory()
                            : Path.of(System.getProperty("user.dir")), agent, injectedSettingsFile));
        } catch (IOException e) {
            throw new IllegalArgumentException("Could not provision Pi MCP adapter", e);
        }

        // For agents where bypass flags must come before the subcommand,
        // insert them here (after executable, before remaining parts)
        String agentKey = agent.toLowerCase();
        if (agentKey.contains("codex")) {
            // codex flags go between executable and subcommand
            List<String> bypassFlags = ai.kompile.cli.main.chat.agent.AgentFlagOverrides.permissionBypassFlags(agent);
            agentCommand.addAll(bypassFlags);
        }

        // Working directory flag for codex
        if (agentKey.contains("codex") && exportResult.getWorkingDirectory() != null) {
            agentCommand.add("-C");
            agentCommand.add(exportResult.getWorkingDirectory().toString());
        }

        // Remaining parts from the resume command
        for (int i = 1; i < resumeParts.length; i++) {
            String part = resumeParts[i];
            if (!part.isEmpty()) {
                agentCommand.add(part);
            }
        }

        // For non-codex agents, append bypass flags at the end
        if (!agentKey.contains("codex") && supportsNativeResumePermissionBypass(agent)) {
            ai.kompile.cli.main.chat.agent.AgentFlagOverrides.addPermissionBypassFlags(
                    agentCommand, agent, true, exportResult.getWorkingDirectory());
        }

        return agentCommand;
    }

    private boolean supportsNativeResumePermissionBypass(String agent) {
        return agent == null || !agent.toLowerCase(Locale.ROOT).contains("opencode");
    }

    /**
     * Configure MCP access for a native resume. Codex's, Claude Code's, Qwen Code's and
     * OpenCode's configs are process-local because rewriting a shared config races with
     * concurrent Kompile processes. An OpenCode launch also needs
     * {@link McpToolInjection#applyLaunchEnvironment} with the returned file.
     *
     * @return the settings file to restore after exit, or {@code null} for Codex
     */
    static Path configureNativeResumeMcp(List<String> agentCommand, Path workingDirectory,
                                         String agent, String sseUrl) throws IOException {
        String agentKey = agent != null ? agent.toLowerCase(Locale.ROOT) : "";
        if (agentKey.contains("codex")) {
            List<String> overrides =
                    McpToolInjection.codexCommandLineOverrides(workingDirectory);
            if (overrides.isEmpty()) {
                throw new IOException("Could not resolve kompile CLI launcher for MCP injection");
            }
            agentCommand.addAll(1, overrides);
            return null;
        }
        Path settingsFile = McpToolInjection.injectTools(
                workingDirectory, agent, sseUrl);
        agentCommand.addAll(1, McpToolInjection.commandLineOverrides(workingDirectory, agent, settingsFile));
        return settingsFile;
    }

    private String resolveResumeMcpSseUrl(String agent) {
        if (prefersStdioMcpForResume(agent)) {
            return null;
        }
        return ai.kompile.cli.main.chat.McpUrlResolver.resolveOnce(null, 0);
    }

    private boolean prefersStdioMcpForResume(String agent) {
        String agentKey = agent != null ? agent.toLowerCase(Locale.ROOT) : "";
        return agentKey.contains("codex");
    }

    private String mcpModeForResume(String agent, String sseUrl) {
        return prefersStdioMcpForResume(agent) || sseUrl == null || sseUrl.isBlank() ? "stdio" : "sse";
    }

    /**
     * Show help information.
     */
    private void showHelp() {
        terminal.writer().print("\033[2J"); terminal.writer().flush();
        terminal.writer().println(BOLD + CYAN + "Resume Tool Help" + RESET);
        terminal.writer().println(DIM + "─".repeat(80) + RESET);
        terminal.writer().println();
        terminal.writer().println("Commands:");
        terminal.writer().println("  " + GREEN + "<1-9>" + RESET + "                      Switch to agent tab (quick select)");
        terminal.writer().println("  " + GREEN + "tab <n>" + RESET + "                      Switch to agent tab (1-based number)");
        terminal.writer().println("  " + GREEN + "search <query>" + RESET + "                Search conversations by keyword");
        terminal.writer().println("  " + GREEN + "filter agent=<name>" + RESET + "          Filter by agent name");
        terminal.writer().println("  " + GREEN + "filter source=<name>" + RESET + "          Filter by source (kompile, claude-code, etc.)");
        terminal.writer().println("  " + GREEN + "sort date [asc|desc]" + RESET + "          Sort by date (default: desc, most recent first)");
        terminal.writer().println("  " + GREEN + "sort title [asc|desc]" + RESET + "         Sort by title (default: asc, A-Z)");
        terminal.writer().println("  " + GREEN + "sort agent [asc|desc]" + RESET + "         Sort by agent name (default: asc, with date secondary)");
        terminal.writer().println("  " + GREEN + "page <n>" + RESET + "                      Go to specific page number (1-based)");
        terminal.writer().println("  " + GREEN + "expand <row|session-id>" + RESET + "       Toggle inline metadata and transcript preview");
        terminal.writer().println("  " + GREEN + "view <session-id>" + RESET + "             View conversation transcript");
        terminal.writer().println("  " + GREEN + "migrate <session-id>" + RESET + "          Migrate conversation to different format");
        terminal.writer().println("  " + GREEN + "resume <session-id>" + RESET + "           Resume conversation with designated agent");
        terminal.writer().println("  " + GREEN + "resume <session-id> <uuid>" + RESET + "    Resume with a specific target session UUID");
        terminal.writer().println("  " + GREEN + "resume-all [options]" + RESET + "          Restore recently active exited/crashed chats in new terminals");
        terminal.writer().println("                                   Options: --active-within MINUTES (default 30), --dry-run, --recent N, --all, --yes, --list, --unlock-all");
        terminal.writer().println("  " + GREEN + "all" + RESET + "                           Load conversations from ALL projects");
        terminal.writer().println("  " + GREEN + "local" + RESET + "                         Show only current directory's conversations");
        terminal.writer().println("  " + GREEN + "next" + RESET + "                          Next page of conversations");
        terminal.writer().println("  " + GREEN + "prev" + RESET + "                          Previous page of conversations");
        terminal.writer().println("  " + GREEN + "clear" + RESET + "                         Clear all filters and reset sort");
        terminal.writer().println("  " + GREEN + "back" + RESET + "                           Return to main menu");
        terminal.writer().println("  " + GREEN + "q" + RESET + "                             Quit the resume tool");
        terminal.writer().println();
        terminal.writer().println(DIM + "Press Enter to continue..." + RESET);
        lineReader.readLine();
    }

    /**
     * Conversation summary record for the resume tool.
     */
    record ConversationSummary(
            String sessionId,
            String title,
            String started,
            String agent,
            String source,
            String lastModified,
            long lastModifiedTimestamp,
            int messageCount,
            String workingDirectory
    ) {
        private ConversationSummary(
                String sessionId,
                String title,
                String started,
                String agent,
                String source,
                String lastModified,
                long lastModifiedTimestamp) {
            this(sessionId, title, started, agent, source, lastModified,
                    lastModifiedTimestamp, -1, null);
        }

        private ConversationSummary withTitle(String newTitle) {
            return new ConversationSummary(
                    sessionId, newTitle, started, agent, source, lastModified,
                    lastModifiedTimestamp, messageCount, workingDirectory);
        }
    }
}
