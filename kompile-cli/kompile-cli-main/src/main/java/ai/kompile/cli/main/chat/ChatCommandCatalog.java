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
            "quit", "exit", "resources", "resource-monitor", "help", "auth", "setup", "provider", "tools", "subagents", "subagent-config",
            "btw", "local-tools", "tool", "local-tool", "status", "dashboard", "title", "history", "diffs", "clear", "redraw",
            "dashboard-summary", "dashboard-tools", "dashboard-judge", "dashboard-tests", "dashboard-disk",
            "dashboard-messages", "dashboard-crawl",
            "dashboard-graph", "dashboard-tokens", "dashboard-tasks", "dashboard-processes", "dashboard-timeline", "timeline",
            "restart", "reset", "reset-all", "compact", "auto-compact", "rag", "agents", "local-agents",
            "agent", "local-agent", "config", "sessions", "ask", "agent-chat", "crawl", "conversations",
            "transcript", "copy", "memory", "recall", "reminder", "reminder-global", "gc",
            "policy-enforce", "policy-enforce-global", "continue",
            "continue-trigger", "hooks",
            "permissions", "todos", "todos-ongoing", "todos-completed", "todos-canceled", "progress-reports", "progress-reports-subagents", "test-milestones",
            "plan", "queue", "queues", "queue-send", "queue-send-all", "queue-remove", "queue-edit",
            "queue-move", "queue-clear", "queue-status", "loop", "loop-global", "loop-bounded",
            "loop-broadcast", "message-broadcast", "jobs", "jobs-remove",
            "jobs-clear", "activity", "processes", "process-kill", "process-output", "process-status",
            "process-monitors", "statusbar", "auto-dequeue", "stats", "usage", "passthrough", "resume", "resume-all", "mode", "menu",
            "skills", "roles", "role", "model", "thinking", "fast", "ultracode", "mcp", "enforce", "enforcer", "judge", "judge-global",
            "direction", "deflection", "forward", "image", "file", "attach", "attachments");
    private static final Set<String> TERMINAL = Set.of("quit", "exit", "auth", "setup", "menu", "copy", "statusbar", "resource-monitor", "redraw", "btw");
    private static final Set<String> LIVE = Arrays.stream((
            "clear restart reset reset-all compact auto-compact rag agent local-agent role fast ultracode mcp title "
            + "memory gc permissions plan queue queues queue-send queue-send-all queue-remove queue-edit queue-move "
            + "queue-clear queue-status loop loop-global jobs jobs-remove jobs-clear auto-dequeue passthrough "
            + "resume resume-all mode enforce enforcer judge judge-global direction deflection forward image file attach attachments "
            + "activity processes process-kill process-output process-status process-monitors")
            .split(" ")).collect(Collectors.toUnmodifiableSet());
    /**
     * Answered by the running web harness itself; between runs, from the processes the session's
     * runs recorded and those other sessions share.
     */
    private static final Set<String> LIVE_RUN = Set.of("activity", "processes", "process-kill", "process-output",
            "process-status", "process-monitors", "jobs", "jobs-remove", "jobs-clear");

    public static Set<String> names() { return NAMES; }
    public static boolean isBuiltin(String name) {
        return name != null && NAMES.contains(name.toLowerCase(Locale.ROOT));
    }
    public static boolean isLiveRunCommand(String name) {
        return name != null && LIVE_RUN.contains(name.toLowerCase(Locale.ROOT));
    }
    public static Set<String> liveRunCommands() { return LIVE_RUN; }
    public static WebSupport webSupport(String name) {
        if ("hooks".equals(name) || "permissions".equals(name) || "test-milestones".equals(name) || "subagents".equals(name) || "subagent-config".equals(name) || "help".equals(name) || "usage".equals(name) || "skills".equals(name) || "model".equals(name)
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
                || "queue-status".equals(name) || "clear".equals(name)) return WebSupport.SUPPORTED;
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
                + "\n/usage reads the selected vendor account's credits/allowance windows and resets (when exposed), not session token estimates."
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
                + "share; background tasks live only as long as a run, so /jobs lists none. Other "
                + "commands sent during a live run wait until it finishes; skills queue for the next turn."
                + "\nUse /skills to list reusable prompts. Unsupported commands never go to a model.";
    }
}
