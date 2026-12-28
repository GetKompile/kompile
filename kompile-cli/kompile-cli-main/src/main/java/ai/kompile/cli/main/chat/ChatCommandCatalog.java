package ai.kompile.cli.main.chat;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** CLI-owned catalog of the actual ChatCommandRouter switch, not completion suggestions. */
public final class ChatCommandCatalog {
    private ChatCommandCatalog() { }

    public enum WebSupport { SUPPORTED, TERMINAL_REQUIRED, LIVE_SESSION_REQUIRED, NOT_YET_SUPPORTED }
    public record Entry(String name, WebSupport webSupport) { }

    private static final Set<String> NAMES = Set.of(
            "quit", "exit", "resources", "resource-monitor", "help", "auth", "setup", "onboard", "explain", "install", "provider", "tools",
            "subagents", "subagent-config", "subagent-breakdown", "ui", "workflow",
            "btw", "local-tools", "tool", "local-tool", "status", "dashboard", "title", "history", "diffs", "clear", "redraw",
            "dashboard-summary", "dashboard-tools", "dashboard-judge", "dashboard-tests", "dashboard-disk",
            "dashboard-messages", "dashboard-crawl",
            "dashboard-graph", "dashboard-tokens", "dashboard-tasks", "dashboard-processes", "dashboard-timeline", "timeline",
            "restart", "reset", "reset-all", "recover", "compact", "auto-compact", "local-runtime", "rag", "agents", "local-agents",
            "agent", "local-agent", "config", "sessions", "ask", "agent-chat", "crawl", "conversations",
            "transcript", "copy", "memory", "recall", "reminder", "reminder-global", "gc", "blob-store",
            "sources", "source", "migrate", "integrations", "integration", "extension", "extensions", "plugin", "plugins",
            "policy-enforce", "policy-enforce-global", "continue",
            "continue-trigger", "hooks",
            "permissions", "todos", "todos-ongoing", "todos-completed", "todos-canceled", "progress-reports", "progress-reports-subagents", "test-milestones",
            "plan", "queue", "queues", "queue-send", "queue-send-all", "queue-remove", "queue-edit",
            "queue-move", "queue-clear", "queue-status", "loop", "loop-global", "loop-bounded",
            "loop-broadcast", "message-broadcast", "jobs", "jobs-remove",
            "jobs-clear", "activity", "processes", "process-kill", "process-output", "process-logs", "process-log", "process-status",
            "process-monitors", "process-config", "process-enforcer", "build-enforcer", "statusbar", "auto-dequeue", "stats", "usage", "cost", "passthrough", "resume", "resume-all", "mode", "menu",
            "skills", "roles", "role", "model", "model-workflows", "thinking", "fast", "ultracode", "mcp", "acp", "enforce", "enforcer", "judge", "judge-global",
            "direction", "deflection", "forward", "image", "file", "attach", "attachments");
    // /workflow runs the interactive team wizard; web gate approvals use their own workflowApprove input.
    private static final Set<String> TERMINAL = Set.of("quit", "exit", "setup", "install", "menu", "copy", "statusbar",
            "resource-monitor", "redraw", "btw", "ui", "workflow", "acp", "migrate",
            // They restart, relaunch, hand over or browse the terminal itself, or fill its pending-attachment
            // list; the web reply names the web counterpart (new chat, agent menu, chat list, attach button).
            "restart", "reset", "reset-all", "passthrough", "resume", "resume-all", "forward",
            "image", "file", "attach", "attachments");
    /**
     * Session maintenance over the terminal's durable owners (WebMaintenanceCommands): the transcript
     * title, memory, saved auto-compaction settings, gc, the configured MCP servers, the run's agent,
     * planning mode, and the judge grammar under its /enforce and /enforcer names.
     */
    private static final Set<String> MAINTENANCE = Set.of("title", "memory", "compact", "auto-compact", "local-runtime", "gc", "blob-store",
            "sources", "source", "integrations", "integration", "extension", "extensions", "plugin", "plugins", "mcp",
            "model-workflows",
            "agent", "local-agent", "mode", "enforce", "enforcer");
    /**
     * Reports, listings and agent messages answered from the same owners the terminal reads, keyed
     * by the web session id (WebTaskReports, WebSessionReports).
     */
    private static final Set<String> REPORTS = java.util.stream.Stream.concat(
            Set.of("progress-reports", "progress-reports-subagents", "todos", "todos-ongoing", "todos-completed",
                    "todos-canceled", "subagent-breakdown", "stats", "dashboard", "plan", "timeline",
                    "diffs", "sessions", "conversations", "history", "transcript", "recall", "tools", "local-tools",
                    "agents", "local-agents", "roles", "status", "explain", "onboard", "ask", "agent-chat",
                    "process-logs", "process-log",
                    "message-broadcast", "loop-broadcast").stream(),
            // Every dashboard report; web runs journal their activity, so timeline reads them too.
            DashboardCommands.TOPICS.stream().map(topic -> "dashboard-" + topic))
            .collect(Collectors.toUnmodifiableSet());
    /**
     * Answered by a live web run as soon as they arrive, as the terminal answers them mid-turn:
     * they read, message other agents, or (ask, agent-chat) queue input for the next tool boundary.
     * Other supported builtins change what the next run does and wait for the run to finish;
     * a live run answers /dashboard-processes itself, from its processes panel.
     */
    private static final Set<String> DURING_RUN = java.util.stream.Stream.concat(REPORTS.stream()
            .filter(name -> !name.equals("plan") && !name.equals("dashboard-processes")),
            // Read-only route views, and crawl controls, which act on another process.
            Set.of("auth", "config", "provider", "crawl").stream())
            .collect(Collectors.toUnmodifiableSet());
    /**
     * Configuration and control commands (WebSessionCommands): resource policy, the chat's route,
     * direct tool calls and crawl-run controls.
     */
    private static final Set<String> CONTROLS = Set.of("auth", "resources", "config", "provider", "tool", "local-tool", "crawl");
    /**
     * Reports a native passthrough chat answers too: they read stores keyed by the session id or
     * message other agents, whichever harness ran the chat. Listings of Kompile's own agent, tools
     * and route are left out; they do not describe the native agent.
     */
    private static final Set<String> PASSTHROUGH_REPORTS = java.util.stream.Stream.concat(
            Set.of("progress-reports", "progress-reports-subagents", "todos", "todos-ongoing", "todos-completed",
                    "todos-canceled", "subagent-breakdown", "stats", "dashboard", "timeline", "diffs", "sessions",
                    "conversations", "history", "transcript", "recall", "explain", "onboard", "message-broadcast", "loop-broadcast",
                    "process-logs", "process-log",
                    "crawl", "resources", "title").stream(),
            DashboardCommands.TOPICS.stream().map(topic -> "dashboard-" + topic))
            .collect(Collectors.toUnmodifiableSet());
    private static final Set<String> LIVE = Arrays.stream((
            "clear recover rag role fast ultracode permissions plan queue queues queue-send queue-send-all queue-remove "
            + "queue-edit queue-move queue-clear queue-status loop loop-global jobs jobs-remove jobs-clear auto-dequeue "
            + "judge judge-global direction deflection "
            + "activity processes process-kill process-output process-status process-monitors process-config")
            .split(" ")).collect(Collectors.toUnmodifiableSet());
    /**
     * Answered by the running web harness itself; between runs, from the processes the session's
     * runs recorded and those other sessions share.
     */
    private static final Set<String> LIVE_RUN = Set.of("activity", "processes", "process-kill", "process-output",
            "process-status", "process-monitors", "process-config", "jobs", "jobs-remove", "jobs-clear");

    public static Set<String> names() { return NAMES; }
    public static boolean isBuiltin(String name) {
        return name != null && NAMES.contains(name.toLowerCase(Locale.ROOT));
    }
    public static boolean isLiveRunCommand(String name) {
        return name != null && LIVE_RUN.contains(name.toLowerCase(Locale.ROOT));
    }
    public static Set<String> liveRunCommands() { return LIVE_RUN; }
    /** Whether a live web run answers {@code name} immediately instead of after the run. */
    public static boolean answersDuringRun(String name) {
        return name != null && DURING_RUN.contains(name.toLowerCase(Locale.ROOT));
    }
    /** Whether a native passthrough chat answers {@code name} from the same stores a standard chat reads. */
    public static boolean answersInPassthrough(String name) {
        return name != null && PASSTHROUGH_REPORTS.contains(name.toLowerCase(Locale.ROOT));
    }
    public static WebSupport webSupport(String name) {
        if ("hooks".equals(name) || "permissions".equals(name) || "test-milestones".equals(name) || "subagents".equals(name) || "subagent-config".equals(name)
                || "build-enforcer".equals(name) || "process-enforcer".equals(name)
                || "help".equals(name) || "usage".equals(name) || "cost".equals(name) || "skills".equals(name) || "model".equals(name)
                || "role".equals(name) || "thinking".equals(name) || "fast".equals(name) || "ultracode".equals(name)
                || "reminder".equals(name) || "reminder-global".equals(name)
                || "policy-enforce".equals(name) || "policy-enforce-global".equals(name)
                || "loop-bounded".equals(name)
                || "continue".equals(name) || "continue-trigger".equals(name)
                || "judge".equals(name) || "judge-global".equals(name)
                || "loop".equals(name) || "loop-global".equals(name)
                || "queue".equals(name) || "queues".equals(name)
                || "queue-remove".equals(name) || "queue-edit".equals(name)
                || "queue-move".equals(name) || "queue-clear".equals(name)
                || "queue-status".equals(name) || "clear".equals(name)
                || REPORTS.contains(name) || CONTROLS.contains(name) || MAINTENANCE.contains(name)) return WebSupport.SUPPORTED;
        if (TERMINAL.contains(name)) return WebSupport.TERMINAL_REQUIRED;
        if (LIVE.contains(name)) return WebSupport.LIVE_SESSION_REQUIRED;
        return WebSupport.NOT_YET_SUPPORTED;
    }
    public static List<Entry> entries() {
        return NAMES.stream().sorted().map(n -> new Entry("/" + n, webSupport(n))).toList();
    }
    public static String webHelp() {
        return "Web slash commands (CLI-owned; foundation, not terminal parity):\n"
                + entries().stream().map(e -> e.name() + " — " + e.webSupport())
                .collect(Collectors.joining("\n"))
                + "\n/model is fully supported over web input: bare /model lists locally known "
                + "models (no live provider call), /model <id> validates and persists the selection "
                + "for the session; later MODEL_INPUT turns use it."
                + "\n/subagents saved lists this workspace's durable children; show <session-id> reads bounded history, and resume <JSON> continues the child through the host's normal delegation policy."
                + "\n/subagent-config edits shared concurrency, model bans and child failover; /model failover edits this session's fallback routes. Both are available in Settings, with staged Save/Cancel and credential references only."
                + "\n/build-enforcer and /process-enforcer toggle deterministic build/process enforcement and manage regex command bans (status, on, off, ban <regex>, unban <regex>, clear-bans, save <JSON>); also editable in Settings and Processes -> Limits & Policy."
                + "\n/usage reads the selected vendor account's credits/allowance windows and resets (when exposed), not session token estimates."
                + "\n/cost reports journaled model requests for this project in what they spend: subscription quota"
                + " (each row's share of the window, split per week) for plan requests, dollars only for API-key"
                + " requests (default last 24h;"
                + " /cost 7d, /cost today, /cost yesterday, /cost session for this whole chat since it began,"
                + " /cost turns for this chat per message,"
                + " /cost quota for the full subscription quota report (tokens per 1% fitted from vendor readings, by account);"
                + " drill down with /cost subagents (or main), agent=<name>, model=<id>, vendor=<route>, account=<label>,"
                + " which compose with any span, quota and --by session|agent|model|day|turn|vendor|account|source; --from/--to,"
                + " --all-projects, --json)."
                + "\n/thinking lists supported effort options for the session's provider/model; "
                + "/thinking <value> or /thinking default persists the choice for this session only."
                + "\n/role and /fast are fully supported over web input: the bare form returns the "
                + "current selection (with an optional menu), the explicit form validates and "
                + "persists it durably per session id + working directory; /role '' clears the "
                + "selection and /fast on|off persists the toggle."
                + "\n/ultracode is supported over web input like /fast (Claude Code route only): "
                + "on|off persists the toggle; web input cannot run live model discovery, so a "
                + "model without xhigh effort starts Claude Code at its highest level instead."
                + "\n/reminder, /reminder-global, /loop, and /loop-global are fully supported over "
                + "web input (list/add/clear/pause/resume/remove persist through the same managers "
                + "as the interactive CLI); loop run-now requires a live chat process and reports "
                + "that honestly instead of pretending to fire."
                + "\n/policy-enforce and /policy-enforce-global edit the same item lists, trigger "
                + "and auditor files as the interactive CLI; audits themselves (including run) fire "
                + "inside a live chat process, so run reports that instead of pretending to audit."
                + "\n/continue is fully supported over web input: the auto-reply configuration is "
                + "project-global file-backed state, so on/off/keywords/reply edits persist for the "
                + "interactive CLI too; the firing itself stays a live-session behavior."
                + "\n/continue-trigger is the trigger-focused view of that same configuration: "
                + "list/add/remove/reset/test/on/off/reply persist to the same project-global file "
                + "and fire the same auto-reply as /continue."
                + "\n/judge and /judge-global support the durable controls over web input: the "
                + "global master switch (harness config) and per-session guidance (\"/judge "
                + "feedback <text>\") persist in the same files the live CLI reads; live-session "
                + "controls (override, approvals, restart, agent, judgements) report honestly."
                + "\n/processes, /activity, /process-output, /process-status, /process-kill, /jobs, "
                + "/jobs-remove and /jobs-clear answer during a live run and between runs. Between runs "
                + "they answer from the processes this session's runs recorded and those other sessions "
                + "share. /process-config [global] show|enable|disable|set|unset|reset|test-pattern|exclude sets "
                + "runtime and test-run timeouts, the idle timeout, a concurrency cap and exempt commands for this "
                + "session or every session; background tasks live only as long as a run, so /jobs lists none. Reports, listings,"
                + " broadcasts and /ask also answer during a live run (/ask queues for the next tool boundary);"
                + " commands that change the next run wait until it finishes; skills queue for the next turn."
                + "\n/todos (and -ongoing, -completed, -canceled), /progress-reports [n], /progress-reports-subagents [n],"
                + " /dashboard [topic] and /dashboard-<topic> read the same task list, progress log, subagent runs,"
                + " insights and token journal as the terminal, for this chat's session (panel controls stay"
                + " terminal-side). /timeline [selectors] | next | inspect:ID | tokens ... pages this chat's activity"
                + " journal (the page cursor is kept per chat); the Tasks panel's Timeline, Older and Follow buttons page it,"
                + " and Follow streams new evidence as it is journaled, between runs too."
                + " /subagent-breakdown [id|latest] lists this project's subagents only."
                + "\n/status, /diffs [n], /sessions, /conversations, /transcript, /history, /recall <query>, /tools and"
                + " /agents report from the terminal's own stores for this chat; /status context answers during a run."
                + " /roles lists roles (/role <name> switches); /ask and /agent-chat send a message to this chat's agent."
                + "\n/message-broadcast <message> queues a message for every other active agent; /loop-broadcast edits"
                + " the session's broadcast loops (they fire while the session is open in a terminal; run <id> sends now)."
                + "\n/config shows this chat's route and /provider names it; both open Session configuration, whose"
                + " route wizard changes it. /resources [show|rules|json|check <command>|rule <id> low|high <exe> ...]"
                + " reads and edits the resource policy (the wizard forms need a terminal). /tool <name> [json] and"
                + " /local-tool make one tool call as this chat's agent with its approvals; a call that would ask is"
                + " refused, as are background launches. /crawl [status|events <run>|pause|resume|step|approve|stop [run]]"
                + " shows kompile crawl runs and sends them the terminal's controls."
                + "\n/title [text] shows or renames this chat. /memory [show|search <query>|compact [global] [apply]]"
                + " reads memory (the on/off toggles stay terminal-side). /auto-compact [on|off|threshold N%|reserve|"
                + "context|output <tokens|auto>] shows and saves the compaction settings later runs use. /gc [run|chats|"
                + "purge|memory|pin|unpin|restore ...] reports and cleans the Kompile home (dry run unless --yes)."
                + " /mcp lists the configured MCP servers. /agent shows the run's agent (the agent menu switches it)."
                + " /mode standard|plan is /plan off|on. /enforce and /enforcer are /judge."
                + " Changing auto-compaction, applying gc and applying memory compaction need management permission."
                + "\n/restart, /reset, /passthrough, /resume, /forward and the attachment commands belong to the"
                + " terminal; their web replies name the new chat, agent menu, chat list or attach button instead."
                + "\nIn a native passthrough chat, the task, progress, timeline, dashboard, session and broadcast reports"
                + " above answer too, as does /title; listings of Kompile's own agent and tools do not apply there."
                + "\n/stats is this chat's journaled usage; /stats tools ... is the terminal's token drill-down."
                + "\n/plan on|off persists planning mode for this chat: each later message is planned read-only first."
                + "\n/subagents lists the agents a task can delegate to; /subagents saved | show <id> | resume <JSON>"
                + " manage this workspace's durable children."
                + "\nUse /skills to list reusable prompts. Unsupported commands never go to a model.";
    }
}
