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

package ai.kompile.cli.main.chat;

import ai.kompile.cli.common.mcp.McpSseClient;
import ai.kompile.utils.FormatUtils;
import ai.kompile.cli.main.chat.render.ChatDisplayBlock;
import org.jline.reader.Candidate;
import org.jline.reader.Buffer;
import org.jline.reader.Completer;
import org.jline.reader.LineReader;
import org.jline.reader.ParsedLine;
import org.jline.reader.Widget;
import org.jline.reader.impl.LineReaderImpl;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.jline.utils.AttributedString;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * JLine3 tab completer for the chat REPL.
 * Completes slash commands (with descriptions), tool names, skill names,
 * agent names, role names, sub-arguments, and file paths.
 */
public class ChatCompleter implements Completer {

    // ── All slash commands with descriptions ────────────────────────────────

    private static final Map<String, String> COMMANDS = new LinkedHashMap<>();
    static {
        // Chat & agents
        COMMANDS.put("/help", "Show help message");
        COMMANDS.put("/setup", "Run setup wizard");
        COMMANDS.put("/onboard", "Guided onboarding wizard: detect/download harnesses, subagents, imports, peers");
        COMMANDS.put("/explain", "Show overview of everything installed and configured (harnesses, subagents, auth, limits, LSP, peers)");
        COMMANDS.put("/auth", "Choose vendor, authentication route, credential, then model");
        COMMANDS.put("/provider", "Alias for /auth");
        COMMANDS.put("/status", "Connection and session info");
        COMMANDS.put("/agent", "Switch or show current agent");
        COMMANDS.put("/agents", "List available agents");
        COMMANDS.put("/local-agent", "Switch local agent");
        COMMANDS.put("/local-agents", "List local agents");
        COMMANDS.put("/install", "Install an agent harness CLI (claude, codex, opencode, agy)");
        COMMANDS.put("/extension", "List, inspect, install (dir/.zip/URL), or remove CLI extensions");
        COMMANDS.put("/agent-chat", "Direct agent chat");
        COMMANDS.put("/subagents", "List available subagents");
        COMMANDS.put("/subagent-config", "Configure subagent concurrency, model bans and failover");
        COMMANDS.put("/subagent-breakdown", "Where a subagent's tokens came from: startup, skills, tool loads, results");
        COMMANDS.put("/ask", "Ask a question");
        COMMANDS.put("/btw", "Side question answered outside the conversation (never added to history)");

        // Tools
        COMMANDS.put("/tool", "Invoke a tool by name");
        COMMANDS.put("/tools", "List available tools");
        COMMANDS.put("/local-tool", "Invoke a local tool by name");
        COMMANDS.put("/local-tools", "List local tools");

        // Context & memory
        COMMANDS.put("/history", "Show conversation history");
        COMMANDS.put("/diffs", "Recent session diffs, newest first; /diffs [count] (default 20; 1–100)");
        COMMANDS.put("/clear", "Start a new conversation in this process");
        COMMANDS.put("/reset", "Restart this session in a new process");
        COMMANDS.put("/reset-all", "Restart every active CLI chat session");
        COMMANDS.put("/restart", "Alias for /reset");
        COMMANDS.put("/recover", "Recover conversation journal: reload from disk, fork to new session, or status");
        COMMANDS.put("/compact", "Summarize context; /compact reviewed prepares explicit scope retirement");
        COMMANDS.put("/auto-compact", "Configure automatic model-aware compaction");
        COMMANDS.put("/local-runtime", "Show or override local model prefill/KV/chunk sizing (auto by default)");
        COMMANDS.put("/memory", "Show, search or compact memory");
        COMMANDS.put("/gc", "Inspect & clean disk stores (/gc = dry-run report, /gc --yes = clean defaults, /gc help)");
        COMMANDS.put("/blob-store", "Configure, sync, search, read, restore, or serve remote archive/transcript blob stores");
        COMMANDS.put("/sources", "Unified harness sources (peers + blob stores + local dirs + harnesses) for memories, transcripts, skills, roles & configs");
        COMMANDS.put("/source", "Alias for /sources");
        COMMANDS.put("/migrate", "Migrate memories, transcripts, and other components between peers (wizard or CLI flags)");
        COMMANDS.put("/recall", "Recall from memory");
        COMMANDS.put("/transcript", "Show transcript");
        COMMANDS.put("/copy", "Copy the latest assistant response");
        COMMANDS.put("/conversations", "List conversations");
        COMMANDS.put("/sessions", "List sessions");
        COMMANDS.put("/title", "Show or change the session title");
        COMMANDS.put("/timeline", "Session activity timeline; next/inspect:EVENT_ID/follow/stop (alias: /dashboard-timeline)");
        COMMANDS.put("/dashboard", "Session summary and report discovery; /dashboard <topic> for tools/judge/tests/disk/messages/crawl/graph/tokens/tasks/processes; refresh/show/hide/status controls");
        for (String topic : DashboardCommands.TOPICS) {
            COMMANDS.put("/dashboard-" + topic, topic.equals("timeline")
                    ? "Session activity timeline; next/inspect:EVENT_ID/follow/stop"
                    : "On-demand " + topic + " report; session:ID and supported topic filters");
        }
        COMMANDS.put("/hooks", "Manage tool hooks: list, add, edit, enable, disable, delete");
        COMMANDS.put("/reminder", "List or add session reminders");
        COMMANDS.put("/reminder-global", "List or add project-global reminders");
        COMMANDS.put("/policy-enforce", "Audit session policy items every N turns or interval");
        COMMANDS.put("/policy-enforce-global", "Project policy items, audit trigger and auditor");
        COMMANDS.put("/continue", "Auto-reply to agent questions (keywords configurable)");
        COMMANDS.put("/continue-trigger", "Manage /continue trigger keywords (same config)");

        // RAG & planning
        COMMANDS.put("/rag", "Toggle or configure RAG");
        COMMANDS.put("/plan", "Toggle plan mode");
        COMMANDS.put("/todos", "Show todo list; /todos done|cancel|reopen|start <id> changes a task");
        COMMANDS.put("/todos-ongoing", "Show pending + in-progress tasks");
        COMMANDS.put("/todos-completed", "Show completed tasks");
        COMMANDS.put("/todos-canceled", "Show cancelled tasks");
        COMMANDS.put("/progress-reports", "Show the last n agent progress reports (default 1)");
        COMMANDS.put("/progress-reports-subagents", "Show the last n subagent progress reports (default 1)");
        COMMANDS.put("/test-milestones", "Recent session test milestones (auto capture + agent records)");
        COMMANDS.put("/eval", "Agent evaluation suites: list, report, show, inspect, create, compare, trend, delete");
        COMMANDS.put("/perf", "Performance harness: report, recommend, config, stats, reset");
        COMMANDS.put("/gateway", "Tool Gateway & command guardrails: status, rules, reload, setup");
        COMMANDS.put("/guardrails", "Alias for /gateway (Tool Gateway & command guardrails)");

        // Config & permissions
        COMMANDS.put("/config", "Show or edit configuration");
        COMMANDS.put("/permissions", "Manage permissions");
        COMMANDS.put("/model", "Choose a model for the current vendor (/auth switches vendors)");
        COMMANDS.put("/thinking", "Show or set reasoning/thinking effort for this session");
        COMMANDS.put("/fast", "Toggle provider fast/priority mode");
        COMMANDS.put("/ultracode", "Toggle Claude Code ultracode workflows (Claude Code route only)");
        COMMANDS.put("/mcp", "Show or reconnect this session's MCP servers (Claude Code route only)");
        COMMANDS.put("/mode", "Switch interaction mode");

        // Queue & jobs
        COMMANDS.put("/queue", "Show message queue");
        COMMANDS.put("/queues", "List all queues");
        COMMANDS.put("/queue-send", "Send message to queue");
        COMMANDS.put("/queue-send-all", "Send to all queues");
        COMMANDS.put("/queue-remove", "Remove from queue");
        COMMANDS.put("/queue-edit", "Edit a queued message");
        COMMANDS.put("/queue-move", "Reorder a queued message");
        COMMANDS.put("/queue-clear", "Clear queue");
        COMMANDS.put("/queue-status", "Show queue status");
        COMMANDS.put("/jobs", "List background jobs");
        COMMANDS.put("/jobs-remove", "Remove a background job");
        COMMANDS.put("/jobs-clear", "Clear all jobs");
        COMMANDS.put("/activity", "Show local work or the live project-agent dashboard");
        COMMANDS.put("/ui", "Display wizard: layout, sidebar and inline content");
        COMMANDS.put("/redraw", "Repaint the entire TUI without clearing the conversation");
        COMMANDS.put("/cost", "Model requests and dollar cost (or quota windows), drillable by subagents/main and agent/model/vendor/account (default 24h)");
        COMMANDS.put("/usage", "Show vendor account credits, usage windows and reset times");
        COMMANDS.put("/resources", "Configure tool-argument resource rules or preview a call");
        COMMANDS.put("/resource-monitor", "Live per-chat CPU/RSS/GPU and managed subprocess controls");
        COMMANDS.put("/processes", "Show processes & subagents");
        COMMANDS.put("/process-monitors", "List or cancel process monitors");
        COMMANDS.put("/process-config", "Background process timeouts and limits, for this session or global");
        COMMANDS.put("/process-enforcer", "Configure process enforcer toggle and regex bans for process/shell commands");
        COMMANDS.put("/build-enforcer", "Configure build enforcer toggle and regex bans for build commands");
        COMMANDS.put("/process-kill", "Kill a running process");
        COMMANDS.put("/process-output", "View process output");
        COMMANDS.put("/process-logs", "Browse, tail, page, search, or grep managed process & runtime logs");
        COMMANDS.put("/process-log", "Tail or inspect a managed process/runtime log (alias for /process-logs)");
        COMMANDS.put("/process-status", "Show process or watcher status");
        COMMANDS.put("/statusbar", "Toggle status bar");
        COMMANDS.put("/auto-dequeue", "Toggle auto-dequeue");
        COMMANDS.put("/loop", "Schedule recurring tasks for this session");
        COMMANDS.put("/loop-global", "Schedule recurring tasks for this project");
        COMMANDS.put("/loop-bounded", "Recurring prompt that stops after a count or duration bound");
        COMMANDS.put("/loop-broadcast", "Recurring message sent to every other active agent");
        COMMANDS.put("/message-broadcast", "Queue a message for every other active agent");
        COMMANDS.put("/stats", "Session stats; /stats tools [tool:NAME session:ID call:ID offset:N] for token drill-down");

        // Roles & skills
        COMMANDS.put("/skills", "List available skills");
        COMMANDS.put("/roles", "Manage roles");
        COMMANDS.put("/role", "Show or assign role");
        COMMANDS.put("/workflow", "Workflow team: status, gates, participant models");
        COMMANDS.put("/judge", "Judge control, policy, direction, and global switch");
        COMMANDS.put("/judge-global", "Persistent judge master switch");
        COMMANDS.put("/rules", "Show active judge policy rules");
        COMMANDS.put("/archive", "List archived enforced turns");
        COMMANDS.put("/rollback", "Roll back archived turns");
        COMMANDS.put("/diff", "Show an archived turn diff");
        COMMANDS.put("/purge", "Purge session diff archive");

        // Passthrough & forwarding
        COMMANDS.put("/passthrough", "Toggle passthrough mode");
        COMMANDS.put("/keys", "Forward keys directly to the agent");
        COMMANDS.put("/render", "Show or set managed render mode");
        COMMANDS.put("/forward", "Forward command to agent");
        COMMANDS.put("/resume", "Browse and resume one session");
        COMMANDS.put("/resume-all", "Restore recent exited or crashed sessions");
        COMMANDS.put("/menu", "Show menu");

        // Files & attachments
        COMMANDS.put("/image", "Attach an image file");
        COMMANDS.put("/file", "Attach a file");
        COMMANDS.put("/attach", "Attach a file");
        COMMANDS.put("/attachments", "List attachments");

        // Exit
        COMMANDS.put("/quit", "Exit the chat");
        COMMANDS.put("/exit", "Exit the chat");
    }

    /** Every completed slash command, in menu order (read-only). */
    public static java.util.Set<String> commandNames() {
        return java.util.Collections.unmodifiableSet(COMMANDS.keySet());
    }

    /** The menu description of {@code command} ("/name"), or "" when it has none. */
    public static String description(String command) {
        return COMMANDS.getOrDefault(command, "");
    }

    /** Subcommands/sub-arguments of {@code command} ("/name"), in menu order. */
    public static List<String[]> subArguments(String command) {
        if (command == null || command.isBlank()) {
            return List.of();
        }
        return SUB_ARGS.getOrDefault(command.toLowerCase(Locale.ROOT), List.of());
    }

    // ── Sub-argument definitions ────────────────────────────────────────────

    private static final Map<String, List<String[]>> SUB_ARGS = new LinkedHashMap<>();
    static {
        SUB_ARGS.put("/resource-monitor", List.of(
                new String[]{"show", "Open live resource page"},
                new String[]{"status", "Read a single resource snapshot"},
                new String[]{"stop", "Stop updates and return to chat (children keep running)"},
                new String[]{"kill", "Stop a registered child: <id|watchdog:id> confirm"},
                new String[]{"embeddings", "Release idle folder embeddings: stop confirm"},
                new String[]{"help", "Show monitor controls and metric coverage"}));
        List<String[]> judgeArgs = List.of(
                new String[]{"status", "Show unified judge status"},
                new String[]{"on", "Enable the judge for this session"},
                new String[]{"off", "Disable the judge for this session"},
                new String[]{"pause", "Legacy alias for off"},
                new String[]{"resume", "Legacy alias for on"},
                new String[]{"global", "Persistent master switch: on, off, or status"},
                new String[]{"workflow", "Configure required skills and deterministic workflow gates"},
                new String[]{"judgements", "Show recorded judgements"},
                new String[]{"config", "Show project judge policy config"},
                new String[]{"show", "Legacy alias for status"},
                new String[]{"rules", "Show active judge policy rules"},
                new String[]{"init", "Configure project judge policy"},
                new String[]{"delete", "Remove project judge policy config"},
                new String[]{"reload", "Reload all project judge components"},
                new String[]{"run", "Show standalone compatibility command"},
                new String[]{"direction", "Configure goal-drift direction checks"},
                new String[]{"memory", "Memory call before every response (on|off)"},
                new String[]{"chat", "Talk with the judge"},
                new String[]{"cost", "Dedicated judge token & cost breakdown (default: this session; or 24h|7d|all|models|agents|turns|quota)"},
                new String[]{"feedback", "Durable guidance for every verdict"},
                new String[]{"override", "Arm one-shot report-only turn"},
                new String[]{"restart", "Restart judge backends with fresh credentials"},
                new String[]{"agent", "Switch the judge agent"}
        );
        // Legacy aliases remain parseable/completable when typed explicitly, but only
        // /judge is advertised as a top-level concept.
        SUB_ARGS.put("/enforce", judgeArgs);
        SUB_ARGS.put("/enforcer", judgeArgs);
        SUB_ARGS.put("/judge", judgeArgs);
        SUB_ARGS.put("/judge-global", List.of(
                new String[]{"status", "Show the persistent master switch"},
                new String[]{"on", "Enable the judge globally"},
                new String[]{"off", "Disable the judge globally"}
        ));
        SUB_ARGS.put("/resume-all", List.of(
                new String[]{"--dry-run", "Preview commands without launching"},
                new String[]{"--list", "List the resumable batch"},
                new String[]{"--active-within", "Window in minutes (default 30)"},
                new String[]{"--recent", "Override the recent-session limit"},
                new String[]{"--all", "Restore every resumable tracked chat"},
                new String[]{"--agent", "Filter by recorded agent"},
                new String[]{"--project", "Filter by project directory"},
                new String[]{"--status", "Show registry and terminal status"},
                new String[]{"--terminal", "Override the terminal emulator"},
                new String[]{"--set-recent", "Persist the default recent limit"},
                new String[]{"--set-terminal", "Persist the terminal emulator"},
                new String[]{"--set-terminal-args", "Persist terminal arguments"},
                new String[]{"--prune", "Remove old tracked sessions"}
        ));
        SUB_ARGS.put("/ui", List.of(
                new String[]{"preset focused", "Chat/thinking inline; tools in sidebar"},
                new String[]{"preset classic", "Existing inline presentation"},
                new String[]{"preset verbose", "Inline detail plus result navigation"},
                new String[]{"layout auto", "Responsive split or results drawer"},
                new String[]{"sidebar toggle", "Toggle sidebar or open narrow-screen drawer"},
                new String[]{"sidebar focus", "Navigate results without changing input target"},
                new String[]{"results", "Open full-width result list"},
                new String[]{"inspect", "Open selected result"},
                new String[]{"set", "Change a display setting"},
                new String[]{"save project", "Save explicit project overrides"},
                new String[]{"save global", "Save explicit global preferences"},
                new String[]{"save session", "Persist overrides for this conversation"},
                new String[]{"close", "Return to chat"},
                new String[]{"status", "Show effective display preferences"}
        ));
        SUB_ARGS.put("/rag", List.of(
                new String[]{"on", "Enable RAG"},
                new String[]{"off", "Disable RAG"}
        ));
        SUB_ARGS.put("/plan", List.of(
                new String[]{"on", "Enable plan mode"},
                new String[]{"off", "Disable plan mode"}
        ));
        SUB_ARGS.put("/dashboard", java.util.Arrays.asList(
                new String[]{"refresh", "Fetch the configured dashboard now"},
                new String[]{"show", "Show the retained project dashboard"},
                new String[]{"hide", "Hide the project dashboard"},
                new String[]{"status", "Show dashboard configuration and snapshot status"},
                new String[]{"summary", "Session overview + report discovery"},
                new String[]{"tools", "Tool-call usage and timing report"},
                new String[]{"judge", "Judge verdicts report"},
                new String[]{"tests", "Test milestones report"},
                new String[]{"disk", "Disk space under ~/.kompile, cache first"},
                new String[]{"messages", "Edit-coordinator mailbox: pending + ack latency"},
                new String[]{"crawl", "Crawl jobs report"},
                new String[]{"graph", "Knowledge graph report"},
                new String[]{"tokens", "Project token usage report"},
                new String[]{"tasks", "Session todo list report"},
                new String[]{"processes", "Process panel with timing aggregates"},
                new String[]{"timeline", "Session activity timeline"}));
        for (String topic : DashboardCommands.TOPICS) {
            if (List.of("summary", "tools", "tokens", "judge", "timeline", "tasks", "messages").contains(topic)) {
                SUB_ARGS.put("/dashboard-" + topic, topic.equals("tasks")
                        ? java.util.Collections.singletonList(new String[]{"session:", "Exact transcript session ID"})
                        : List.of(new String[]{"session:", "Exact session ID (case preserved)"},
                                new String[]{"last 2 hours", "Bound the report window"}));
            }
        }
        List<String[]> tokenFilters = List.of(new String[]{"tokens", "Tool payload/model token coverage"},
                new String[]{"tool:", "Exact tool name"}, new String[]{"call:", "Exact call ID"},
                new String[]{"session:", "Exact session ID"}, new String[]{"offset:", "Tool-token row offset only"},
                new String[]{"last 2 hours", "Bound the report window"});
        SUB_ARGS.put("/cost", List.of(
                new String[]{"24h", "Last 24 hours (default)"}, new String[]{"7d", "Last 7 days"},
                new String[]{"today", "Since local midnight"}, new String[]{"yesterday", "All of yesterday"},
                new String[]{"session", "This chat and the subagents it launched"},
                new String[]{"turns", "This chat, one row per message you sent (subagents included)"},
                new String[]{"models", "By model; after turns or session, splits each row by model"},
                new String[]{"vendors", "By vendor (the provider route)"},
                new String[]{"accounts", "By the vendor account or API key each request was charged to"},
                new String[]{"quota", "Quota windows: tokens per 1% fitted from vendor readings, share per row"},
                new String[]{"subagents", "Only subagent requests (exclude the launching chat's own)"},
                new String[]{"main", "Only this chat's own requests (exclude subagents)"},
                new String[]{"agent=", "Only requests from an agent whose name contains this"},
                new String[]{"model=", "Only requests whose model id contains this"},
                new String[]{"vendor=", "Only requests on a provider route whose name contains this"},
                new String[]{"account=", "Only requests charged to an account whose label contains this"},
                new String[]{"--from", "Exact range start: 2026-11-21 or 2026-11-21T14:00"},
                new String[]{"--to", "Exact range end (a bare date includes that day)"},
                new String[]{"--by model", "Group by model (also: session, agent, day, turn, vendor, account, source)"},
                new String[]{"--by turn,model", "Each message split by model (second: agent, model, day, vendor, account, source)"},
                new String[]{"--all-projects", "Every project, not just this one"},
                new String[]{"--json", "Output as JSON"}));
        SUB_ARGS.put("/dashboard-tools", tokenFilters);
        SUB_ARGS.put("/dashboard-tokens", tokenFilters);
        SUB_ARGS.put("/dashboard-timeline", List.of(
                new String[]{"tokens", "Project token usage over time, per model (last 7 days)"},
                new String[]{"session:", "Exact conversation ID"}, new String[]{"run:", "Exact run ID"},
                new String[]{"kind:", "Activity event type"}, new String[]{"outcome:", "Activity outcome"},
                new String[]{"from:", "Start ISO instant"}, new String[]{"to:", "End ISO instant"},
                new String[]{"limit:", "Rows, 1..100"}, new String[]{"next", "Older journal page"},
                new String[]{"inspect:", "Exact displayed event ID"}, new String[]{"follow", "Opt-in metadata follow"},
                new String[]{"stop", "Stop timeline follow"}));
        SUB_ARGS.put("/timeline", SUB_ARGS.get("/dashboard-timeline"));
        List<String[]> loopArgs = List.of(
                new String[]{"add", "Add a recurring prompt"},
                new String[]{"list", "List scheduled loops"},
                new String[]{"clear", "Clear all loops in this scope"},
                new String[]{"pause", "Pause a loop by id"},
                new String[]{"resume", "Resume a loop by id"},
                new String[]{"run", "Run a loop immediately"},
                new String[]{"remove", "Remove a loop by id"}
        );
        SUB_ARGS.put("/hooks", List.of(
                new String[]{"list", "List effective hooks and paths"},
                new String[]{"project", "Manage project hooks"}, new String[]{"global", "Manage global hooks"},
                new String[]{"add", "Add a hook from JSON"}, new String[]{"edit", "Edit a hook by ID and JSON"},
                new String[]{"get", "Inspect a hook"}, new String[]{"enable", "Enable a hook"},
                new String[]{"disable", "Disable a hook"}, new String[]{"delete", "Delete a hook"},
                new String[]{"help", "Hook command syntax"}));
        SUB_ARGS.put("/loop", loopArgs);
        SUB_ARGS.put("/loop-global", loopArgs);
        SUB_ARGS.put("/loop-bounded", List.of(
                new String[]{"add", "Add a bounded loop"},
                new String[]{"list", "List bounded loops"},
                new String[]{"clear", "Clear all bounded loops"},
                new String[]{"pause", "Pause a bounded loop by id"},
                new String[]{"resume", "Resume a bounded loop by id"},
                new String[]{"run", "Run a bounded loop immediately"},
                new String[]{"remove", "Remove a bounded loop by id"}
        ));
        SUB_ARGS.put("/loop-broadcast", loopArgs);
        SUB_ARGS.put("/compact", List.<String[]>of(
                new String[]{"reviewed", "Prepare an exact older-scope review; apply the returned JSON explicitly"}));
        SUB_ARGS.put("/recover", List.of(
                new String[]{"reload", "Reload and repair the current session's journal from disk"},
                new String[]{"fork", "Rescue current in-memory context into a brand-new session"},
                new String[]{"status", "Show conversation journal health, free disk space, and last error"}));
        SUB_ARGS.put("/memory", List.of(
                new String[]{"show", "Show loaded MEMORY.md content"},
                new String[]{"search", "Search all memory sources"},
                new String[]{"compact", "Collapse duplicate memories (dry run; add apply, global)"},
                new String[]{"reload", "Reload MEMORY.md from disk"},
                new String[]{"on", "Enable memory"},
                new String[]{"off", "Disable memory"}));
        SUB_ARGS.put("/gc", List.of(
                new String[]{"report", "Dry-run breakdown of every store (default without --yes)"},
                new String[]{"run", "Clean default targets (chats, logs, temp, session-tmp, process-output, aux-state, compress, native-libs) or opt-in (cache, external-caches, search-index, memory, drafts); add --yes"},
                new String[]{"compress", "Losslessly compress archived chats & idle logs in place (add --yes)"},
                new String[]{"chats", "Archive and pack idle sessions (--older-than N; add --yes)"},
                new String[]{"purge", "Compact journals & search-index (--grace N, --yes; 'trash --delete-conversations' to delete archived chats)"},
                new String[]{"memory", "Report or apply the memory dedupe plan (add --yes)"},
                new String[]{"drafts", "Repack loose JGit objects in .kompile/drafts.git (add --yes)"},
                new String[]{"pin", "Protect a session from retention: /gc pin <session-id>"},
                new String[]{"unpin", "Allow retention again: /gc unpin <session-id>"},
                new String[]{"restore", "Restore an archived session: /gc restore <session-id>"},
                new String[]{"help", "Show /gc usage"}));
        SUB_ARGS.put("/extension", List.of(
                new String[]{"list", "List composed and installed extensions"},
                new String[]{"inspect", "Inspect an extension by id: /extension inspect <id> [--json]"},
                new String[]{"install", "Install an extension from a local dir, .zip, or https:// URL"},
                new String[]{"remove", "Deactivate an installed process extension: /extension remove <id>"},
                new String[]{"help", "Show /extension usage"}));
        SUB_ARGS.put("/blob-store", List.of(
                new String[]{"status", "Show configured stores, cached shards, and serve state"},
                new String[]{"setup", "Interactive blob store setup wizard (masked secret input)"},
                new String[]{"list", "List configured blob stores"},
                new String[]{"add", "Add a store: /blob-store add <name> provider=s3|filesystem|kompile-http ..."},
                new String[]{"config", "Modify an existing store: /blob-store config <name> key=value ..."},
                new String[]{"remove", "Remove a store: /blob-store remove <name> [--remove-credentials]"},
                new String[]{"test", "Verify store connectivity and permissions"},
                new String[]{"sync", "Push local packed archives & pull remote indexes (add --yes to apply)"},
                new String[]{"search", "Search remote/archived transcripts: /blob-store search <query>"},
                new String[]{"read", "Page a remote transcript or log: /blob-store read <session-id|key>"},
                new String[]{"restore", "Restore a remote archived session: /blob-store restore <session-id> --yes"},
                new String[]{"serve", "Expose this harness's transcripts over TLS: /blob-store serve start|stop|status"},
                new String[]{"reset", "Clear blob store configuration (add --yes)"},
                new String[]{"help", "Show /blob-store usage"}));
        SUB_ARGS.put("/sources", List.of(
                new String[]{"status", "Show configured sources and discovered attachable backends"},
                new String[]{"list", "List configured harness sources"},
                new String[]{"discover", "Discover attachable peers, blob stores, and external harnesses"},
                new String[]{"auto-attach", "Attach all discovered backends (add --yes to apply)"},
                new String[]{"add", "Add a source: /sources add <name> type=peer|blob-store|github-releases|local-dir|external-harness ref=..."},
                new String[]{"config", "Modify a source: /sources config <name> mode=... components=... priority=N"},
                new String[]{"remove", "Remove a configured source: /sources remove <name>"},
                new String[]{"test", "Check connectivity and readability/writability"},
                new String[]{"catalog", "List installable runtimes, backend libs & extensions in a source: /sources catalog <source> [--kind ...]"},
                new String[]{"install", "Install local-runtime, backend-libs or extension from a source: /sources install <source> [artifactId] [--yes]"},
                new String[]{"publish", "Publish a runtime/backend/extension artifact to a writable source: /sources publish <source> <file> --kind ... --yes"},
                new String[]{"search", "Search across local + mixed sources: /sources search <query> [--component ...]"},
                new String[]{"items", "List items in a source component: /sources items <source> <component>"},
                new String[]{"read", "Read an item from any source: /sources read <source> <component> <path>"},
                new String[]{"write", "Write an item to a writable source: /sources write <source> <component> <path> --file ... --yes"},
                new String[]{"pull", "Pull/import components from a source into local Kompile home (--yes)"},
                new String[]{"push", "Push/export local components to a writable source (--yes)"},
                new String[]{"help", "Show /sources usage"}));
        SUB_ARGS.put("/migrate", List.of(
                new String[]{"--from", "Source peer (local, local:/path, registered peer, or user@host)"},
                new String[]{"--to", "Destination peer (local, local:/path, registered peer, or user@host)"},
                new String[]{"--components", "Components or presets: memories,transcripts,skills,roles,portable-all,all"},
                new String[]{"--exclude", "Exclude specific components after expanding --components"},
                new String[]{"--scope", "Scope: global or project:<absolute-path>"},
                new String[]{"--on-conflict", "Conflict policy: skip | overwrite | abort (default: skip)"},
                new String[]{"--dry-run", "Preview the migration plan without writing"},
                new String[]{"--move", "Delete migrated files from source after verified write (--yes)"},
                new String[]{"--yes", "Authorize migration without interactive confirmation"},
                new String[]{"--list-peers", "List available local and registered peers"},
                new String[]{"--list-components", "List available components and presets"},
                new String[]{"--wizard", "Open the interactive numbered migration wizard"},
                new String[]{"--help", "Show /migrate usage"}));
        SUB_ARGS.put("/auto-compact", List.of(
                new String[]{"status", "Show active model limits and trigger"},
                new String[]{"on", "Enable automatic compaction"},
                new String[]{"off", "Disable automatic compaction"},
                new String[]{"threshold", "Set trigger percentage"},
                new String[]{"reserve", "Set reserved input headroom"},
                new String[]{"context", "Override context window"},
                new String[]{"output", "Override max output tokens"},
                new String[]{"local-mode", "Set local compaction mode: tiered (default) or fast"}
        ));
        SUB_ARGS.put("/local-runtime", List.of(
                new String[]{"status", "Show declared context and active/configured prefill, KV, and chunk limits"},
                new String[]{"prefill", "Override maxPrefillLength (<tokens|auto|0> [global])"},
                new String[]{"kv", "Override maxKvCacheLength (<tokens|auto|0> [global])"},
                new String[]{"chunk", "Override prefillChunkSize (<tokens|auto|0> [global])"},
                new String[]{"reset", "Reset overrides back to hardware+model auto-sizing ([global])"}
        ));
        SUB_ARGS.put("/model", List.of(
                new String[]{"status", "Show the active model and failover state"},
                new String[]{"ladder", "Open the failover wizard; ladder status shows saved routes"},
                new String[]{"failover", "Open the failover wizard (alias for ladder)"}
        ));
        SUB_ARGS.put("/fast", List.of(
                new String[]{"on", "Request fast mode (higher cost)"},
                new String[]{"off", "Use standard speed"},
                new String[]{"status", "Show fast-mode preference"}
        ));
        SUB_ARGS.put("/mcp", List.of(
                new String[]{"status", "Show this session's MCP servers"},
                new String[]{"reconnect", "Restart MCP servers in place (--force stops running jobs)"}
        ));
        SUB_ARGS.put("/ultracode", List.of(
                new String[]{"on", "Plan workflows at xhigh effort (more tokens)"},
                new String[]{"off", "Use the selected effort level"},
                new String[]{"status", "Show ultracode preference"}
        ));
        SUB_ARGS.put("/mode", List.of(
                new String[]{"standard", "Standard chat mode"},
                new String[]{"passthrough", "Agent passthrough mode"},
                new String[]{"plan", "Planning mode"}
        ));
        List<String[]> reminderArgs = List.of(
                new String[]{"list", "List configured reminders"},
                new String[]{"add", "Add a reminder"},
                new String[]{"clear", "Clear configured reminders"}
        );
        SUB_ARGS.put("/reminder", reminderArgs);
        SUB_ARGS.put("/reminder-global", reminderArgs);
        List<String[]> policyArgs = List.of(
                new String[]{"status", "Items, trigger, auditor and last audit"},
                new String[]{"add", "Add a policy item"},
                new String[]{"list", "List policy items"},
                new String[]{"remove", "Remove policy item <n>"},
                new String[]{"clear", "Clear policy items"},
                new String[]{"every", "Audit every N turns or a /loop duration (30m)"},
                new String[]{"off", "Stop automatic audits"},
                new String[]{"reset", "Fall back to the project trigger"},
                new String[]{"agent", "Auditor: <type>|role:<name> [model|thinking|provider|auth|purpose <v>]"},
                new String[]{"run", "Audit now"}
        );
        SUB_ARGS.put("/policy-enforce", policyArgs);
        SUB_ARGS.put("/policy-enforce-global", policyArgs);
        SUB_ARGS.put("/continue", List.of(
                new String[]{"on", "Enable auto-reply"},
                new String[]{"off", "Disable auto-reply"},
                new String[]{"status", "Show keywords, reply, and budget"},
                new String[]{"list", "List trigger keywords"},
                new String[]{"add", "Add trigger keywords"},
                new String[]{"remove", "Remove trigger keywords"},
                new String[]{"reply", "Show or set the auto-reply text"},
                new String[]{"reset", "Restore default keywords"},
                new String[]{"test", "Preview whether a text would trigger"},
                new String[]{"help", "Show usage"}
        ));
        // Trigger-focused alias: same store, same matcher, so the same subcommands apply.
        SUB_ARGS.put("/continue-trigger", List.of(
                new String[]{"list", "List trigger keywords"},
                new String[]{"add", "Add trigger keywords"},
                new String[]{"remove", "Remove trigger keywords"},
                new String[]{"reset", "Restore default keywords"},
                new String[]{"test", "Preview whether a text would trigger"},
                new String[]{"on", "Enable auto-reply"},
                new String[]{"off", "Disable auto-reply"},
                new String[]{"reply", "Show or set the auto-reply text"}
        ));
        SUB_ARGS.put("/render", List.of(
                new String[]{"mirror", "Render the agent terminal directly"},
                new String[]{"decoded", "Render the decoded transcript"},
                new String[]{"decode", "Alias for decoded render mode"}
        ));
        List<String[]> activityArgs = List.of(
                new String[]{"agents", "Open the live project-agent dashboard"},
                new String[]{"agent", "Filter the project dashboard by agent or session"},
                new String[]{"refresh", "Refresh the project-agent dashboard"},
                new String[]{"session", "Open a read-only conversation activity summary"},
                new String[]{"project", "Browse retained activity for this project"},
                new String[]{"global", "Browse all locally known retained activity"},
                new String[]{"history", "Alias for global retained activity"},
                new String[]{"outcomes", "Browse recorded outcomes and evidence"},
                new String[]{"transcript", "Inspect a permitted transcript without resuming"},
                new String[]{"detail", "Open retained events and source evidence"},
                new String[]{"search", "Filter retained activity metadata"},
                new String[]{"next", "Read the next bounded activity page"},
                new String[]{"previous", "Read the previous bounded activity page"},
                new String[]{"confirm", "Record deliberate user outcome confirmation"},
                new String[]{"annotate", "Record a non-confirming outcome annotation"},
                new String[]{"local", "Show local processes and subagents"},
                new String[]{"enter", "Inspect activity or subagent"},
                new String[]{"inspect", "Inspect activity or subagent"},
                new String[]{"status", "Inspect activity status"},
                new String[]{"logs", "Show activity logs"},
                new String[]{"kill", "Kill or cancel activity"},
                new String[]{"remove", "Remove completed activity"},
                new String[]{"clear", "Clear completed activities"},
                new String[]{"close", "Close activity menu"}
        );
        SUB_ARGS.put("/subagent-config", List.of(
                new String[]{"status", "Show process-wide subagent count and policy"},
                new String[]{"max", "Set maximum concurrent children; 0 disables, unlimited removes the cap"},
                new String[]{"ban", "Ban model ids matching a glob (* and ?)"},
                new String[]{"unban", "Remove an exact model ban pattern"},
                new String[]{"clear-bans", "Remove all model bans"},
                new String[]{"budget", "Set the per-run token budget; unlimited disables"},
                new String[]{"ceiling", "Set the request-context ceiling in tokens; off disables"},
                new String[]{"time", "Set the per-run wall-clock limit in minutes; off disables"},
                new String[]{"autoresume", "Resume a worker that died without posting its report"},
                new String[]{"grace", "Delay in seconds before the worker auto-resume fires"},
                new String[]{"failover", "Configure saved fallback routes and thinking"},
                new String[]{"help", "Show subagent policy usage"}
        ));
        SUB_ARGS.put("/process-enforcer", List.of(
                new String[]{"status", "Show process enforcer status and saved regex bans"},
                new String[]{"on", "Enable the process enforcer"},
                new String[]{"off", "Disable the process enforcer without deleting saved bans"},
                new String[]{"ban", "Add a regex pattern blocking matching process/shell commands"},
                new String[]{"unban", "Remove a saved process ban pattern (exact text or 1-based index)"},
                new String[]{"clear-bans", "Remove all saved process ban patterns"},
                new String[]{"help", "Show process enforcer usage"}
        ));
        SUB_ARGS.put("/build-enforcer", List.of(
                new String[]{"status", "Show build enforcer status, built-in tools, and saved regex bans"},
                new String[]{"on", "Enable the build enforcer (raw-shell redirect + regex bans)"},
                new String[]{"off", "Disable the build enforcer without deleting saved bans"},
                new String[]{"ban", "Add a regex pattern blocking matching build commands"},
                new String[]{"unban", "Remove a saved build ban pattern (exact text or 1-based index)"},
                new String[]{"clear-bans", "Remove all saved build ban patterns"},
                new String[]{"help", "Show build enforcer usage"}
        ));
        SUB_ARGS.put("/resources", List.of(
                new String[]{"setup", "Interactive resource configuration wizard"},
                new String[]{"add", "Interactive add-rule wizard"},
                new String[]{"show", "Show effective resource policy and sources"},
                new String[]{"sources", "Show configuration precedence and origins"},
                new String[]{"rules", "List ordered resource rules"},
                new String[]{"check", "Preview a shell command without executing it"},
                new String[]{"rule", "Add: id low|high executable [argument prefix...]"},
                new String[]{"remove", "Remove a named rule"},
                new String[]{"default", "Set unmatched launches: low or high"},
                new String[]{"unknown-shell", "Set unparsed shell syntax: low or high"},
                new String[]{"inherit", "Clear an override: default, unknown-shell or rules"},
                new String[]{"global", "Configure user defaults rather than this project"},
                new String[]{"json", "Export advanced policy JSON"},
                new String[]{"help", "Show resource configuration help"}
        ));
        SUB_ARGS.put("/process-config", List.of(
                new String[]{"show", "Show the limits in effect and where each comes from"},
                new String[]{"enable", "Enforce the configured limits"},
                new String[]{"disable", "Stop enforcing the limits without forgetting them"},
                new String[]{"exclude", "add|remove a regex for commands exempt from runtime limits"},
                new String[]{"set", "Set maxRuntimeMinutes, testTimeoutMinutes, idleTimeoutMinutes or maxConcurrent"},
                new String[]{"unset", "Clear one setting at this scope"},
                new String[]{"reset", "Clear every setting at this scope"},
                new String[]{"test-pattern", "add|remove a regex that marks a command as a test run"},
                new String[]{"global", "Configure every session rather than this one"},
                new String[]{"help", "Show process configuration help"}
        ));
        SUB_ARGS.put("/workflow", List.of(
                new String[]{"show", "Active team, its gates, and participant models"},
                new String[]{"approve", "Approve the next gate, or a named one"},
                new String[]{"models", "Review a team's participant models"},
                new String[]{"model", "Change one participant's model"},
                new String[]{"create", "Create a team from a template or step by step"},
                new String[]{"list", "Saved teams with their models"},
                new String[]{"delete", "Delete a saved team"}
        ));
        SUB_ARGS.put("/activity", activityArgs);
        SUB_ARGS.put("/processes", activityArgs);
        SUB_ARGS.put("/jobs", activityArgs);
        List<String[]> processLogArgs = List.of(
                new String[]{"list", "List recent managed process & runtime logs"},
                new String[]{"tail", "Tail the last N lines of a log: tail <id> [lines]"},
                new String[]{"read", "Read a line-numbered page: read <id> [offset] [limit]"},
                new String[]{"search", "Literal search inside a log: search <id> <text>"},
                new String[]{"grep", "Regex search with context: grep <id> <pattern> [--context N]"},
                new String[]{"project", "Filter logs to current project .kompile/process-output"},
                new String[]{"global", "Filter logs to ~/.kompile/process-output"},
                new String[]{"runtime", "Filter logs to ~/.kompile/logs runtime logs"},
                new String[]{"subprocess", "Filter logs to ~/.kompile/logs/subprocesses"},
                new String[]{"lsp", "Filter logs to ~/.kompile/logs/lsp"},
                new String[]{"help", "Show /process-logs usage"}
        );
        SUB_ARGS.put("/process-logs", processLogArgs);
        SUB_ARGS.put("/process-log", processLogArgs);
        SUB_ARGS.put("/source", SUB_ARGS.get("/sources"));
        SUB_ARGS.put("/extensions", SUB_ARGS.get("/extension"));
        SUB_ARGS.put("/plugin", SUB_ARGS.get("/extension"));
        SUB_ARGS.put("/plugins", SUB_ARGS.get("/extension"));
        SUB_ARGS.put("/explain", List.of(
                new String[]{"all", "Full overview of everything installed and configured"},
                new String[]{"install", "Kompile install path, variant, and version"},
                new String[]{"harnesses", "Detected external CLI harnesses (claude, codex, opencode, agy)"},
                new String[]{"auth", "Configured provider credentials and native CLI logins"},
                new String[]{"subagents", "Subagent concurrency, budgets, bans, and failover"},
                new String[]{"chat", "Active provider, model, thinking, and auto-compaction"},
                new String[]{"harness", "Judge, performance harness, and edit coordination"},
                new String[]{"processes", "Background process runtime and concurrency limits"},
                new String[]{"enforcer", "Project resource and tool enforcement rules"},
                new String[]{"mcp", "Configured MCP servers and injected tools"},
                new String[]{"lsp", "Language server availability and config"},
                new String[]{"federation", "TLS peer federation status and registered peers"},
                new String[]{"sources", "Unified harness sources (peers, blob stores, local dirs, external harnesses)"},
                new String[]{"commands", "Quick reference of CLI and chat commands"}
        ));
        SUB_ARGS.put("/onboard", List.of(
                new String[]{"status", "Inspect detected harnesses, conversation sources, and peers"},
                new String[]{"--probe-peers", "Also probe live reachability of registered TLS peers"}
        ));
        SUB_ARGS.put("/auth", List.of(
                new String[]{"agy", "Open sign-in for Antigravity (Google Gemini)"},
                new String[]{"claude-code", "Open sign-in for Claude Code (Anthropic subscription)"},
                new String[]{"openai", "Open sign-in / API key management for OpenAI"},
                new String[]{"openai-codex", "Open OAuth sign-in for OpenAI Codex / ChatGPT subscription"},
                new String[]{"anthropic", "Open API key management for Anthropic"},
                new String[]{"gemini", "Open API key / OAuth management for Google Gemini"},
                new String[]{"github-copilot", "Open device-code sign-in for GitHub Copilot"}
        ));
        SUB_ARGS.put("/thinking", List.of(
                new String[]{"status", "Show active thinking/effort setting and supported options"},
                new String[]{"default", "Reset to provider/model default"},
                new String[]{"off", "Disable thinking/reasoning effort (when supported)"},
                new String[]{"low", "Low reasoning effort"},
                new String[]{"medium", "Medium reasoning effort"},
                new String[]{"high", "High reasoning effort"},
                new String[]{"xhigh", "Extra-high reasoning effort (when supported)"},
                new String[]{"max", "Maximum reasoning effort (when supported)"}
        ));
        SUB_ARGS.put("/status", List.<String[]>of(
                new String[]{"context", "Inspect the live conversation context ledger during a run"}
        ));
        SUB_ARGS.put("/stats", List.<String[]>of(
                new String[]{"tools", "Tool token drill-down: /stats tools [tool:NAME session:ID call:ID offset:N]"}
        ));
        SUB_ARGS.put("/process-monitors", List.of(
                new String[]{"list", "List active process completion monitors"},
                new String[]{"cancel", "Stop a completion monitor: /process-monitors cancel <id>"}
        ));
        SUB_ARGS.put("/test-milestones", List.of(
                new String[]{"all", "Include milestones across sessions"},
                new String[]{"session:", "Filter by session id: session:<id>"},
                new String[]{"source:", "Filter by source: source:<name>"},
                new String[]{"module:", "Filter by module: module:<name>"},
                new String[]{"help", "Show /test-milestones usage"}
        ));
        SUB_ARGS.put("/eval", List.of(
                new String[]{"list", "List discovered evaluation suite files"},
                new String[]{"report", "Show past evaluation runs: /eval report [suite]"},
                new String[]{"show", "Inspect one stored run: /eval show <run-id>"},
                new String[]{"inspect", "Validate and summarize a suite file: /eval inspect <file>"},
                new String[]{"create", "Scaffold a new suite file: /eval create <file> [name]"},
                new String[]{"compare", "Compare two runs: /eval compare <run-a> <run-b>"},
                new String[]{"trend", "Show pass-rate trend: /eval trend <suite>"},
                new String[]{"delete", "Delete a stored run: /eval delete <run-id>"},
                new String[]{"run", "Show shell command to execute a suite: /eval run <file>"},
                new String[]{"help", "Show /eval usage"}
        ));
        SUB_ARGS.put("/perf", List.of(
                new String[]{"report", "Show performance leaderboard: /perf report [task]"},
                new String[]{"recommend", "Get model/agent recommendations: /perf recommend [task]"},
                new String[]{"config", "Show performance harness configuration"},
                new String[]{"stats", "Show performance tracking summary"},
                new String[]{"reset", "Reset persisted records (requires --yes)"},
                new String[]{"help", "Show /perf usage"}
        ));
        List<String[]> gatewayArgs = List.of(
                new String[]{"status", "Show Tool Gateway and Command Guardrails status"},
                new String[]{"rules", "List Tool Gateway and Command Guardrail rules"},
                new String[]{"reload", "Reload Tool Gateway config and rules from disk"},
                new String[]{"setup", "Launch the interactive Tool Gateway wizard"},
                new String[]{"help", "Show /gateway usage"}
        );
        SUB_ARGS.put("/gateway", gatewayArgs);
        SUB_ARGS.put("/guardrails", gatewayArgs);
        SUB_ARGS.put("/subagents", List.of(
                new String[]{"saved", "List durable child conversations in this workspace"},
                new String[]{"show", "Read bounded history of a saved child: /subagents show <session-id>"},
                new String[]{"resume", "Continue a saved child: /subagents resume <JSON>"}
        ));
        SUB_ARGS.put("/todos", List.of(
                new String[]{"done", "Mark a task completed: /todos done <id>"},
                new String[]{"start", "Mark a task in progress: /todos start <id>"},
                new String[]{"reopen", "Reopen a task: /todos reopen <id>"},
                new String[]{"cancel", "Cancel a task: /todos cancel <id>"}
        ));
        SUB_ARGS.put("/permissions", List.of(
                new String[]{"list", "Show current tool permission rules"},
                new String[]{"allow", "Allow a tool pattern: /permissions allow <tool>"},
                new String[]{"deny", "Deny a tool pattern: /permissions deny <tool>"},
                new String[]{"reset", "Reset tool permission rules"}
        ));
        SUB_ARGS.put("/crawl", List.of(
                new String[]{"status", "Show active and recent crawl runs"},
                new String[]{"events", "Show events for a crawl run: /crawl events <run>"},
                new String[]{"pause", "Pause a running crawl: /crawl pause [run]"},
                new String[]{"resume", "Resume a paused crawl: /crawl resume [run]"},
                new String[]{"step", "Advance one step: /crawl step [run]"},
                new String[]{"approve", "Approve a crawl gate: /crawl approve [run]"},
                new String[]{"stop", "Stop a crawl run: /crawl stop [run]"}
        ));
    }

    private static final Set<String> TOOL_COMMANDS = Set.of("/tool", "/local-tool");
    private static final Set<String> AGENT_COMMANDS = Set.of("/agent", "/local-agent");
    private static final Set<String> FILE_COMMANDS = Set.of("/image", "/file", "/attach");

    // ── Suppliers ───────────────────────────────────────────────────────────

    private final Supplier<List<McpSseClient.ToolInfo>> toolsSupplier;
    private final Supplier<Set<String>> skillNamesSupplier;
    private final Supplier<Set<String>> agentNamesSupplier;
    private final Supplier<Set<String>> roleNamesSupplier;

    /**
     * Backward-compatible constructor (tools only, no skill/agent/role completion).
     */
    public ChatCompleter(Supplier<List<McpSseClient.ToolInfo>> toolsSupplier) {
        this(toolsSupplier, Set::of);
    }

    /**
     * Backward-compatible constructor (tools + skills, no agent/role completion).
     */
    public ChatCompleter(Supplier<List<McpSseClient.ToolInfo>> toolsSupplier,
                         Supplier<Set<String>> skillNamesSupplier) {
        this(toolsSupplier, skillNamesSupplier, Set::of, Set::of);
    }

    /**
     * Full constructor with all completion sources.
     */
    public ChatCompleter(Supplier<List<McpSseClient.ToolInfo>> toolsSupplier,
                         Supplier<Set<String>> skillNamesSupplier,
                         Supplier<Set<String>> agentNamesSupplier,
                         Supplier<Set<String>> roleNamesSupplier) {
        this.toolsSupplier = toolsSupplier;
        this.skillNamesSupplier = skillNamesSupplier;
        this.agentNamesSupplier = agentNamesSupplier;
        this.roleNamesSupplier = roleNamesSupplier;
    }

    @Override
    public void complete(LineReader reader, ParsedLine line, List<Candidate> candidates) {
        String buffer = line.line();
        int cursor = line.cursor();
        String upToCursor = buffer.substring(0, cursor);

        if (!upToCursor.startsWith("/")) {
            return;
        }

        // If there's a space, we're completing sub-arguments
        int spaceIdx = upToCursor.indexOf(' ');
        if (spaceIdx > 0) {
            String cmd = upToCursor.substring(0, spaceIdx).toLowerCase();
            String argPart = upToCursor.substring(spaceIdx + 1);
            completeSubArgs(cmd, argPart, candidates);
            return;
        }

        // Completing the command name itself
        completeCommandName(upToCursor, candidates);
    }

    // ── Command name completion ─────────────────────────────────────────────

    private void completeCommandName(String upToCursor, List<Candidate> candidates) {
        String prefix = upToCursor.toLowerCase();

        // Built-in commands with descriptions
        for (Map.Entry<String, String> entry : COMMANDS.entrySet()) {
            if (entry.getKey().startsWith(prefix)) {
                candidates.add(new Candidate(
                        entry.getKey(), entry.getKey(), null,
                        entry.getValue(), null, null, true));
            }
        }

        // Skill names (grouped under "skill")
        Set<String> skillNames = skillNamesSupplier.get();
        if (skillNames != null) {
            for (String skill : skillNames) {
                String skillCmd = "/" + skill;
                if (skillCmd.startsWith(prefix)) {
                    candidates.add(new Candidate(
                            skillCmd, skillCmd, "skill", null, null, null, true));
                }
            }
        }
    }

    // ── Sub-argument completion ──────────────────────────────────────────────

    private void completeSubArgs(String cmd, String argPart, List<Candidate> candidates) {
        String argPrefix = argPart.trim().toLowerCase();

        if ("/auth".equals(cmd)) {
            for (String option : List.of("list", "session", "global", "default session", "default global")) {
                if (option.startsWith(argPrefix)) candidates.add(new Candidate(option));
            }
            return;
        }

        // Tool name completion: /tool <name>, /local-tool <name>
        if (TOOL_COMMANDS.contains(cmd)) {
            completeToolNames(argPrefix, candidates);
            return;
        }

        // Agent name completion: /agent <name>, /local-agent <name>
        if (AGENT_COMMANDS.contains(cmd)) {
            completeAgentNames(argPrefix, candidates);
            return;
        }

        // Role name completion: /role <name>
        if ("/role".equals(cmd)) {
            completeRoleNames(argPrefix, candidates);
            return;
        }

        // File path completion: /image <path>, /file <path>, /attach <path>
        if (FILE_COMMANDS.contains(cmd)) {
            completeFilePaths(argPart, candidates);
            return;
        }

        // Static sub-argument completion (enforce, rag, plan, mode)
        List<String[]> subArgs = SUB_ARGS.get(cmd);
        if (subArgs != null) {
            for (String[] sub : subArgs) {
                if (sub[0].startsWith(argPrefix)) {
                    candidates.add(new Candidate(
                            sub[0], sub[0], null, sub[1], null, null, true));
                }
            }
        }
    }

    // ── Tool names ──────────────────────────────────────────────────────────

    private void completeToolNames(String prefix, List<Candidate> candidates) {
        List<McpSseClient.ToolInfo> tools = toolsSupplier.get();
        if (tools == null) return;
        for (McpSseClient.ToolInfo tool : tools) {
            if (tool.getName().toLowerCase().startsWith(prefix)) {
                candidates.add(new Candidate(
                        tool.getName(), tool.getName(), null,
                        tool.getDescription(), null, null, true));
            }
        }
    }

    // ── Agent names ─────────────────────────────────────────────────────────

    private void completeAgentNames(String prefix, List<Candidate> candidates) {
        Set<String> agents = agentNamesSupplier.get();
        if (agents == null) return;
        for (String agent : agents) {
            if (agent.toLowerCase().startsWith(prefix)) {
                candidates.add(new Candidate(
                        agent, agent, "agent", null, null, null, true));
            }
        }
    }

    // ── Role names ──────────────────────────────────────────────────────────

    private void completeRoleNames(String prefix, List<Candidate> candidates) {
        Set<String> roles = roleNamesSupplier.get();
        if (roles == null) return;
        for (String role : roles) {
            if (role.toLowerCase().startsWith(prefix)) {
                candidates.add(new Candidate(
                        role, role, "role", null, null, null, true));
            }
        }
    }

    // ── File paths ──────────────────────────────────────────────────────────

    private void completeFilePaths(String pathArg, List<Candidate> candidates) {
        try {
            Path base;
            String filePrefix;

            if (pathArg.isEmpty()) {
                base = Paths.get(System.getProperty("user.dir"));
                filePrefix = "";
            } else {
                Path path = Paths.get(pathArg);
                if (pathArg.endsWith(File.separator) || pathArg.endsWith("/")) {
                    base = path;
                    filePrefix = "";
                } else {
                    base = path.getParent();
                    filePrefix = path.getFileName().toString().toLowerCase();
                    if (base == null) {
                        base = Paths.get(System.getProperty("user.dir"));
                    }
                }
            }

            if (!Files.isDirectory(base)) {
                return;
            }

            try (Stream<Path> entries = Files.list(base)) {
                entries.forEach(entry -> {
                    String name = entry.getFileName().toString();

                    // Skip hidden files
                    if (name.startsWith(".")) {
                        return;
                    }

                    if (!name.toLowerCase().startsWith(filePrefix)) {
                        return;
                    }

                    boolean isDir = Files.isDirectory(entry);
                    String display = isDir ? name + "/" : name;
                    String value = entry.toString();

                    // Show file size in description
                    String descr = null;
                    if (!isDir) {
                        try {
                            descr = FormatUtils.formatBytes(Files.size(entry));
                        } catch (IOException ignored) {
                        }
                    }

                    // Directories: complete=false so tab continues into subdir
                    candidates.add(new Candidate(
                            value, display, null, descr, null, null, !isDir));
                });
            }
        } catch (IOException | java.nio.file.InvalidPathException ignored) {
        }
    }

    // ── Terminal builder ──────────────────────────────────────────────────────

    /**
     * Builds a system terminal that works in both JVM and GraalVM native image modes.
     * <p>
     * In GraalVM native images, JLine's native JNI/JNA/FFM providers are unavailable and
     * fall back to {@code DumbTerminal}, so native-image launches prefer the {@code exec}
     * provider ({@code stty}/{@code tput} subprocesses). On the JVM, prefer the default
     * in-process provider first (avoiding subprocess forks on every {@code terminal.getSize()}
     * resize check) and fall back to {@code exec} only if the default fails or produces a
     * {@code DumbTerminal}.
     */
    public static Terminal buildSystemTerminal() throws IOException {
        boolean nativeImage = ai.kompile.utils.NativeImageInfo.isRunningInNativeImage();
        if (!nativeImage) {
            try {
                Terminal term = TerminalBuilder.builder()
                        .system(true)
                        .build();
                if (!(term instanceof org.jline.terminal.impl.DumbTerminal)) {
                    return term;
                }
                term.close();
            } catch (Exception ignored) {
                // Default provider failed, try exec fallback below
            }
        }

        // Native image (or JVM fallback when default yielded DumbTerminal): use exec provider
        try {
            Terminal term = TerminalBuilder.builder()
                    .system(true)
                    .provider("exec")
                    .build();
            if (!(term instanceof org.jline.terminal.impl.DumbTerminal)) {
                return term;
            }
            term.close();
        } catch (Exception ignored) {
            // exec provider failed, fall back to default
        }

        return TerminalBuilder.builder()
                .system(true)
                .build();
    }

    // ── Auto-trigger completion on slash ─────────────────────────────────────

    /** Max candidates to show in the non-TUI JLine fallback. */
    private static final int MAX_DISPLAY_CANDIDATES = 15;

    /** Cached reflective handle to LineReaderImpl.post (protected field). */
    private static volatile Field postField;

    /**
     * Marks a SELF_INSERT/BACKWARD_DELETE dispatch so completion updates never
     * call JLine REDISPLAY recursively from inside the active widget.
     */
    private static final ThreadLocal<Boolean> IN_INPUT_WIDGET =
            ThreadLocal.withInitial(() -> false);

    // Mutable routing belongs to ChatUiSession. Unbound callers retain the legacy
    // single-chat route; opt-in hosts bind/capture an explicit owner.

    /** Managed TUI hook for one replaceable in-flight transcript block. */
    @FunctionalInterface
    public interface TranscriptBlockOutput {
        boolean upsert(String key, String content);
    }


    /** Typed presentation sink; true means the host consumed this snapshot. */
    @FunctionalInterface
    public interface DisplayBlockOutput {
        boolean upsert(ChatDisplayBlock block);
    }

    /** Install on the bound session, never on whichever session last had focus. */
    public static void setDisplayBlockOutput(DisplayBlockOutput output) {
        ChatUiSession session = ChatUiSession.current();
        synchronized (session) {
            if (!session.isClosed()) session.displayBlockOutput = output;
        }
    }

    /** Typed-first callers must only emit their legacy rendering when this returns false. */
    public static boolean upsertDisplayBlock(ChatDisplayBlock block) {
        ChatUiSession session = ChatUiSession.current();
        if (session.isClosed() || block == null || block.key().isBlank()) return false;
        DisplayBlockOutput output = session.displayBlockOutput;
        if (output == null) return false;
        try {
            return output.upsert(block);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** One slash-completion row rendered by the managed standard-chat panel. */
    public record CompletionItem(String value, String description) {}

    /**
     * Managed completion sink. Returning {@code true} means the host owns the
     * candidate rows and JLine must keep its scrolling {@code post} area empty.
     */
    @FunctionalInterface
    public interface CompletionDisplay {
        boolean update(List<CompletionItem> items);
    }


    /** Large pasted blocks stay compact in the editor and expand on submit. */
    static final int LARGE_PASTE_THRESHOLD = 1_000;
    private record LargePaste(String token, String content) {}
    private static final Map<LineReader, List<LargePaste>> LARGE_PASTES =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Set<LineReader> PASTE_SUPPORT_READERS =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));


    /** Activity shown after Escape until the next edit or the notice timeout. */
    private static final String INTERRUPTED_ACTIVITY = "Interrupted by user";

    /** DIM ANSI escape. */
    private static final String DIM = "\033[2m";
    /** ANSI reset. */
    private static final String ANSI_RESET = "\033[0m";
    private static final String ANSI_YELLOW = "\033[33m";
    private static final String ANSI_CYAN = "\033[36m";

    /**
     * Stores the terminal reference so the post display can draw borders
     * sized to the actual terminal width.
     */
    public static void setTerminalRef(LineReader reader, Terminal terminal) {
        synchronized (ChatUiSession.current()) {
            if (ChatUiSession.current().isClosed()) return;
            ChatUiSession.current().lineReaderRef = reader;
            ChatUiSession.current().terminalRef = terminal;
        }
    }

    /**
     * Register the active TUI repaint callback. JLine's REDISPLAY redraws the
     * prompt and may clear cursor-addressed transcript rows, so the TUI must
     * repaint its authoritative view immediately afterwards.
     */
    public static void setContentRedraw(Runnable redraw) {
        synchronized (ChatUiSession.current()) {
            if (ChatUiSession.current().isClosed()) return;
            ChatUiSession.current().contentRedraw = redraw;
        }
    }

    /** Register the active TUI transcript sink for asynchronous output. */
    public static void setContentOutput(Consumer<String> output) {
        synchronized (ChatUiSession.current()) {
            if (ChatUiSession.current().isClosed()) return;
            ChatUiSession.current().contentOutput = output;
        }
    }

    /** Register the active TUI sink for replaceable tool/process blocks. */
    public static void setTranscriptBlockOutput(TranscriptBlockOutput output) {
        synchronized (ChatUiSession.current()) {
            if (ChatUiSession.current().isClosed()) return;
            ChatUiSession.current().transcriptBlockOutput = output;
        }
    }

    /** Register the managed standard-chat slash-completion panel. */
    public static void setCompletionDisplay(CompletionDisplay display) {
        synchronized (ChatUiSession.current()) {
            if (ChatUiSession.current().isClosed()) return;
            ChatUiSession.current().completionDisplay = display;
        }
    }

    /**
     * Insert or replace one in-flight transcript block. Returns false outside the
     * managed TUI so callers can retain append-only stdout/headless behavior.
     */
    public static boolean upsertTranscriptBlock(String key, String content) {
        if (ChatUiSession.current().isClosed()) return false;
        TranscriptBlockOutput output = ChatUiSession.current().transcriptBlockOutput;
        if (output == null || key == null || key.isBlank()) return false;
        try {
            return output.upsert(key, content == null ? "" : content);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** Session-owned warning lane; retained while a session is detached. */
    public static void setAlertOutput(Consumer<String> output) {
        synchronized (ChatUiSession.current()) {
            if (!ChatUiSession.current().isClosed()) ChatUiSession.current().alertOutput = output;
        }
    }

    /** Returns false only when no managed header is available. Never writes into input rows. */
    public static boolean showAlert(String text) {
        ChatUiSession owner = ChatUiSession.current();
        if (owner.isClosed() || text == null || text.isBlank()) return true;
        Consumer<String> output = owner.alertOutput;
        if (output == null) return false;
        output.accept(text);
        return true;
    }

    /** Transient UI feedback, not transcript content. Plain terminals retain a readable fallback. */
    public static void showNotice(String text) {
        if (!showAlert(text)) printAbove(text);
    }

    /** Register a listener for activity changes (for example, a terminal tab title). */
    public static void setActivityListener(Consumer<String> listener) {
        synchronized (ChatUiSession.current()) {
            if (ChatUiSession.current().isClosed()) return;
            ChatUiSession.current().activityListener = listener;
        }
    }

    private static void redrawContentView() {
        if (ChatUiSession.current().isClosed()) return;
        Runnable redraw = ChatUiSession.current().contentRedraw;
        if (redraw == null) return;
        try {
            redraw.run();
        } catch (RuntimeException ignored) {
            // The terminal may be shutting down; never break line editing.
        }
    }

    /**
     * Whether a standard-chat line editor is available for managed asynchronous output.
     */
    public static boolean hasLineReader() {
        return !ChatUiSession.current().isClosed() && ChatUiSession.current().lineReaderRef != null;
    }

    /** Release terminal focus without discarding transcript sinks, activity or drafts. */
    public static void detachTerminalRef(LineReader reader) {
        synchronized (ChatUiSession.current()) {
            if (ChatUiSession.current().lineReaderRef == reader) {
                ChatUiSession.current().lineReaderRef = null;
                ChatUiSession.current().terminalRef = null;
            }
        }
    }

    public static void clearTerminalRef(LineReader reader) {
        synchronized (ChatUiSession.current()) {
            if (ChatUiSession.current().lineReaderRef == reader) {
                ChatUiSession.current().lineReaderRef = null;
                ChatUiSession.current().terminalRef = null;
                ChatUiSession.current().contentRedraw = null;
                ChatUiSession.current().contentOutput = null;
                ChatUiSession.current().alertOutput = null;
                ChatUiSession.current().transcriptBlockOutput = null;
                ChatUiSession.current().displayBlockOutput = null;
                ChatUiSession.current().completionDisplay = null;
                ChatUiSession.current().queueSupplier = null;
                ChatUiSession.current().activityLabel = null;
                ChatUiSession.current().activityTerminal = false;
                ChatUiSession.current().activityListener = null;
                ChatUiSession.current().temporaryWindowActive = false;
                LARGE_PASTES.remove(reader);
                PASTE_SUPPORT_READERS.remove(reader);
            }
        }
    }

    public static void setTemporaryWindowActive(boolean active) {
        synchronized (ChatUiSession.current()) {
            if (ChatUiSession.current().isClosed()) return;
            ChatUiSession.current().temporaryWindowActive = active;
        }
    }

    public static boolean isTemporaryWindowActive() {
        return ChatUiSession.current().temporaryWindowActive;
    }

    public static void setActivity(String activity) {
        synchronized (ChatUiSession.current()) {
            if (ChatUiSession.current().isClosed()) return;
            ChatUiSession.current().activityLabel = activity == null || activity.isBlank() ? null : activity;
            ChatUiSession.current().activityTerminal = false;
        }
        notifyActivityListener(ChatUiSession.current().activityLabel);
    }

    private static void notifyActivityListener(String activity) {
        Consumer<String> listener = ChatUiSession.current().activityListener;
        if (listener == null) return;
        try {
            listener.accept(activity);
        } catch (RuntimeException ignored) {
            // Terminal teardown must not interrupt the active chat turn.
        }
    }

    public static String getActivity() {
        return ChatUiSession.current().getActivity();
    }

    /** Mark interruption until the next input edit or ten seconds of inactivity. */
    public static void markInterrupted() {
        markInterrupted(java.util.concurrent.CompletableFuture.delayedExecutor(
                ai.kompile.cli.main.chat.tui.KompileTui.EPHEMERAL_MESSAGE_SECONDS,
                java.util.concurrent.TimeUnit.SECONDS));
    }

    static void markInterrupted(java.util.concurrent.Executor expiryExecutor) {
        ChatUiSession owner = ChatUiSession.current();
        long version;
        synchronized (owner) {
            if (owner.isClosed()) return;
            version = ++owner.interruptionVersion;
            owner.activityLabel = INTERRUPTED_ACTIVITY;
            owner.activityTerminal = true;
        }
        notifyActivityListener(owner.activityLabel);
        expiryExecutor.execute(owner.capture((Runnable) () -> {
            synchronized (owner) {
                if (owner.isClosed() || owner.interruptionVersion != version || !owner.activityTerminal) return;
                owner.activityLabel = null;
                owner.activityTerminal = false;
            }
            notifyActivityListener(owner.activityLabel);
            redrawContentView();
        }));
    }

    public static boolean isActivityTerminal() {
        return ChatUiSession.current().isActivityTerminal();
    }

    /** Clear only the transient interruption marker, preserving normal activity state. */
    public static boolean clearInterruptedOnInput() {
        synchronized (ChatUiSession.current()) {
            if (ChatUiSession.current().isClosed()
                    || !INTERRUPTED_ACTIVITY.equals(ChatUiSession.current().activityLabel)) return false;
            ChatUiSession.current().activityLabel = null;
            ChatUiSession.current().activityTerminal = false;
        }
        notifyActivityListener(null);
        return true;
    }

    /**
     * Print complete lines above the active input buffer. JLine clears and restores
     * the prompt around the output, so background model/tool events cannot erase
     * text the user is typing. Falls back to stdout outside an interactive REPL.
     */
    public static void printAbove(String text) {
        if (ChatUiSession.current().isClosed()) return;
        String line = text == null ? "" : text;
        Consumer<String> output = ChatUiSession.current().contentOutput;
        if (output != null) {
            try {
                // Update the authoritative transcript first. The actual terminal write
                // must go through LineReader.printAbove: unlike callWidget(REDISPLAY),
                // JLine serializes printAbove with its active read loop and restores the
                // prompt/cursor without mutating input state from this background thread.
                output.accept(line);
            } catch (RuntimeException ignored) {
                output = null;
            }
            if (output != null) {
                // The modal owns the terminal surface. Keep recording output above,
                // but defer display until the picker restores the main view.
                if (ChatUiSession.current().temporaryWindowActive) {
                    return;
                }
                // A managed TUI sink schedules one complete frame through the
                // LineReader widget. Do not also call printAbove with raw tool
                // text: terminal auto-wrap can cross the reserved input row.
                if (ChatUiSession.current().contentRedraw != null) {
                    return;
                }
                LineReader reader = ChatUiSession.current().lineReaderRef;
                if (reader instanceof LineReaderImpl impl && impl.isReading()) {
                    try {
                        reader.printAbove(line);
                        return;
                    } catch (RuntimeException ignored) {
                        // JLine may be shutting down; redraw the retained view below.
                    }
                }
                redrawContentView();
                return;
            }
        }
        LineReader reader = ChatUiSession.current().lineReaderRef;
        if (reader instanceof LineReaderImpl impl && impl.isReading()) {
            try {
                reader.printAbove(line);
                return;
            } catch (RuntimeException ignored) {
                // Terminal may be shutting down; preserve the output via stdout.
            }
        }
        if (ChatUiSession.current().usesLegacyOutput()) System.out.println(line);
    }

    /**
     * Sets a supplier that provides queued message strings.
     * When non-empty, queued messages are rendered below the bottom border.
     */
    public static void setQueueSupplier(Supplier<List<String>> supplier) {
        synchronized (ChatUiSession.current()) {
            if (ChatUiSession.current().isClosed()) return;
            ChatUiSession.current().queueSupplier = supplier;
        }
    }

    /**
     * Returns the current terminal width, defaulting to 80 if unknown.
     */
    private static int getTermWidth() {
        Terminal t = ChatUiSession.current().terminalRef;
        if (t != null) {
            int w = t.getWidth();
            if (w > 0) return w;
        }
        return 80;
    }

    /**
     * Installs auto-trigger behavior on a LineReader: typing {@code /} at the
     * start of a line automatically pops up the completion list without requiring Tab.
     * <p>
     * In managed standard chat, candidates use its fixed lower activity rows so
     * they cannot scroll the transcript. Other readers retain the JLine
     * {@code post} fallback.
     */
    public static void enableAutoTrigger(LineReader reader) {
        if (ChatUiSession.current().isClosed()) return;
        if (!(reader instanceof LineReaderImpl impl)) return;

        installPasteSupport(impl);

        // Cache the reflective handle once
        if (postField == null) {
            try {
                postField = LineReaderImpl.class.getDeclaredField("post");
                postField.setAccessible(true);
            } catch (Exception e) {
                // The managed completion panel does not depend on this private
                // JLine field. Non-managed readers still retain plain Tab completion.
                postField = null;
            }
        }

        reader.unsetOpt(LineReader.Option.INSERT_TAB);
        reader.setOpt(LineReader.Option.DISABLE_EVENT_EXPANSION);

        Widget origSelfInsert = impl.getWidgets().get(LineReader.SELF_INSERT);
        Widget origBackDelete = impl.getWidgets().get(LineReader.BACKWARD_DELETE_CHAR);

        impl.getWidgets().put(LineReader.SELF_INSERT, ChatUiSession.current().captureWidget(() -> {
            boolean previous = IN_INPUT_WIDGET.get();
            IN_INPUT_WIDGET.set(true);
            try {
                clearInterruptedOnInput();
                origSelfInsert.apply();
                updatePostDisplay(impl);
                return true;
            } finally {
                IN_INPUT_WIDGET.set(previous);
            }
        }));

        impl.getWidgets().put(LineReader.BACKWARD_DELETE_CHAR, ChatUiSession.current().captureWidget(() -> {
            boolean previous = IN_INPUT_WIDGET.get();
            IN_INPUT_WIDGET.set(true);
            try {
                clearInterruptedOnInput();
                origBackDelete.apply();
                updatePostDisplay(impl);
                return true;
            } finally {
                IN_INPUT_WIDGET.set(previous);
            }
        }));

        Widget origCompleteWord = impl.getWidgets().get(LineReader.COMPLETE_WORD);
        if (origCompleteWord != null) {
            impl.getWidgets().put(LineReader.COMPLETE_WORD, ChatUiSession.current().captureWidget(() -> {
                boolean previous = IN_INPUT_WIDGET.get();
                IN_INPUT_WIDGET.set(true);
                try {
                    boolean result = origCompleteWord.apply();
                    updatePostDisplay(impl);
                    return result;
                } finally {
                    IN_INPUT_WIDGET.set(previous);
                }
            }));
        }

        // Hook up/down history navigation so border updates after recall
        Widget origUp = impl.getWidgets().get(LineReader.UP_LINE_OR_HISTORY);
        if (origUp != null) {
            impl.getWidgets().put(LineReader.UP_LINE_OR_HISTORY, ChatUiSession.current().captureWidget(() -> {
                boolean result = origUp.apply();
                updatePostDisplay(impl);
                return result;
            }));
        }

        Widget origDown = impl.getWidgets().get(LineReader.DOWN_LINE_OR_HISTORY);
        if (origDown != null) {
            impl.getWidgets().put(LineReader.DOWN_LINE_OR_HISTORY, ChatUiSession.current().captureWidget(() -> {
                boolean result = origDown.apply();
                updatePostDisplay(impl);
                return result;
            }));
        }

        // Show the bottom border immediately when the prompt first appears
        setBottomBorderOnly(impl);
    }

    /**
     * Insert clipboard text through JLine. Large blocks are represented by a
     * compact token while editing and restored byte-for-byte before ACCEPT_LINE.
     */
    static boolean insertPastedText(LineReader reader, String text) {
        if (!(reader instanceof LineReaderImpl impl) || text == null || text.isEmpty()) {
            return false;
        }
        boolean previous = IN_INPUT_WIDGET.get();
        IN_INPUT_WIDGET.set(true);
        try {
            clearInterruptedOnInput();
            if (text.codePointCount(0, text.length()) >= LARGE_PASTE_THRESHOLD) {
                writeCompactPaste(impl, text);
            } else {
                impl.getBuffer().write(text);
            }
            updatePostDisplay(impl);
            return true;
        } finally {
            IN_INPUT_WIDGET.set(previous);
        }
    }

    private static void installPasteSupport(LineReaderImpl impl) {
        if (!PASTE_SUPPORT_READERS.add(impl)) return;
        impl.setOpt(LineReader.Option.BRACKETED_PASTE);
        installImagePasteWidgets(impl);

        Widget beginPaste = impl.getWidgets().get(LineReader.BEGIN_PASTE);
        if (beginPaste == null) beginPaste = impl.getBuiltinWidgets().get(LineReader.BEGIN_PASTE);
        if (beginPaste != null) {
            Widget originalBeginPaste = beginPaste;
            impl.getWidgets().put(LineReader.BEGIN_PASTE, ChatUiSession.current().captureWidget(() -> {
                boolean previous = IN_INPUT_WIDGET.get();
                IN_INPUT_WIDGET.set(true);
                try {
                    int beforeLength = impl.getBuffer().length();
                    boolean result = originalBeginPaste.apply();
                    compactInsertedPaste(impl, beforeLength);
                    clearInterruptedOnInput();
                    updatePostDisplay(impl);
                    return result;
                } finally {
                    IN_INPUT_WIDGET.set(previous);
                }
            }));
        }

        Widget acceptLine = impl.getWidgets().get(LineReader.ACCEPT_LINE);
        if (acceptLine == null) acceptLine = impl.getBuiltinWidgets().get(LineReader.ACCEPT_LINE);
        if (acceptLine != null) {
            Widget originalAcceptLine = acceptLine;
            impl.getWidgets().put(LineReader.ACCEPT_LINE, ChatUiSession.current().captureWidget(() -> {
                clearManagedCompletion();
                expandLargePastes(impl);
                try {
                    return originalAcceptLine.apply();
                } finally {
                    LARGE_PASTES.remove(impl);
                }
            }));
        }
    }

    /**
     * Claude Code-style image paste: Ctrl+V (and Alt+V on Windows/WSL) inserts an
     * {@code [Image #N]} chip when the clipboard holds image data; a text clipboard
     * falls through to the normal text paste. The attachment side effect lives in
     * the REPL via {@link #setImageChipAttacher} — this widget only coordinates.
     */
    private static final String IMAGE_PASTE_WIDGET = "image-paste";
    private static volatile Predicate<Path> imageChipAttacher;

    /** Installed by ChatRepl so pasted images join {@code pendingAttachments}. */
    public static void setImageChipAttacher(Predicate<Path> attacher) {
        imageChipAttacher = attacher;
    }

    /** Insert one [Image #N] chip; returns the chip number or -1 when rejected. */
    static int insertImageChip(LineReaderImpl impl, Path stagedImage) {
        Predicate<Path> attacher = imageChipAttacher;
        if (attacher == null) {
            stagedImage.toFile().deleteOnExit();
            return -1;
        }
        int chip = attacher.test(stagedImage) ? nextImageChipNumber(impl) : -1;
        if (chip > 0) {
            impl.getBuffer().write("[Image #" + chip + "]");
            updatePostDisplay(impl);
            return chip;
        }
        stagedImage.toFile().deleteOnExit();
        return -1;
    }

    private static int nextImageChipNumber(LineReaderImpl impl) {
        String buffer = impl.getBuffer().toString();
        int max = 0;
        for (int index = buffer.indexOf("[Image #"); index >= 0;
             index = buffer.indexOf("[Image #", index + 1)) {
            int start = index + "[Image #".length();
            int end = buffer.indexOf(']', start);
            if (end > start) {
                try {
                    max = Math.max(max, Integer.parseInt(buffer.substring(start, end)));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return max + 1;
    }

    private static void installImagePasteWidgets(LineReaderImpl impl) {
        Widget imagePaste = ChatUiSession.current().captureWidget(() -> {
            Optional<Path> staged = ImageClipboardSupport.readClipboardImage();
            if (staged.isPresent()) {
                if (insertImageChip(impl, staged.get()) > 0) return true;
            }
            // Clipboard has text (e.g. a file path) or no image helper — normal paste.
            return insertPastedText(impl, readClipboardText());
        });
        impl.getWidgets().put(IMAGE_PASTE_WIDGET, imagePaste);
        boolean windowsLike = System.getProperty("os.name", "").toLowerCase().contains("win")
                || readProcVersion().contains("microsoft");
        if (windowsLike) {
            impl.getWidgets().put("paste-image-alt", ChatUiSession.current().captureWidget(imagePaste::apply));
        }
        // Bind in every active key map, matching bindBackgroundKey() semantics.
        // Alt+V on Windows/WSL arrives as ESC 'v'; a two-char key sequence binds it.
        org.jline.reader.Reference pasteRef = new org.jline.reader.Reference(IMAGE_PASTE_WIDGET);
        org.jline.reader.Reference altPasteRef = new org.jline.reader.Reference("paste-image-alt");
        for (org.jline.keymap.KeyMap<org.jline.reader.Binding> keyMap : impl.getKeyMaps().values()) {
            if (keyMap == null) continue;
            keyMap.bind(pasteRef, org.jline.keymap.KeyMap.ctrl('V'));
            if (windowsLike) {
                keyMap.bind(altPasteRef, "\u001bv");
            }
        }
    }

    private static String readProcVersion() {
        try {
            return Files.readString(Path.of("/proc/version")).toLowerCase();
        } catch (Exception e) {
            return "";
        }
    }

    private static String readClipboardText() {
        return ClipboardUtil.readFromClipboard().orElse("");
    }

    private static void compactInsertedPaste(LineReaderImpl impl, int beforeLength) {
        Buffer buffer = impl.getBuffer();
        int added = buffer.length() - beforeLength;
        if (added < LARGE_PASTE_THRESHOLD) return;
        int end = buffer.cursor();
        int start = end - added;
        if (start < 0 || end > buffer.length()) return;
        String pasted = buffer.substring(start, end);
        buffer.cursor(end);
        if (buffer.backspace(added) != added) return;
        writeCompactPaste(impl, pasted);
    }

    private static void writeCompactPaste(LineReaderImpl impl, String text) {
        int characterCount = text.codePointCount(0, text.length());
        String token = String.format(Locale.ROOT,
                "[Pasted %,d characters]", characterCount);
        LARGE_PASTES.computeIfAbsent(impl, ignored -> new ArrayList<>())
                .add(new LargePaste(token, text));
        impl.getBuffer().write(token);
    }

    private static void expandLargePastes(LineReaderImpl impl) {
        List<LargePaste> pastes = LARGE_PASTES.get(impl);
        if (pastes == null || pastes.isEmpty()) return;
        StringBuilder expanded = new StringBuilder(impl.getBuffer().toString());
        int searchFrom = 0;
        for (LargePaste paste : List.copyOf(pastes)) {
            int index = expanded.indexOf(paste.token(), searchFrom);
            if (index < 0) continue; // token was intentionally edited or deleted
            expanded.replace(index, index + paste.token().length(), paste.content());
            searchFrom = index + paste.content().length();
        }
        impl.getBuffer().clear();
        impl.getBuffer().write(expanded);
    }

    /**
     * Compatibility hook retained for callers. Persistent post restoration was
     * removed because its delayed redisplay raced asynchronous transcript output
     * and produced blank-line/feed corruption while the user was idle.
     */
    public static void schedulePostRestore() {
        // Slash candidates are installed synchronously by updatePostDisplay().
    }

    /**
     * Builds the bottom border string with ANSI dim styling.
     */
    private static String buildBottomBorder() {
        int borderWidth = Math.max(20, Math.min(getTermWidth(), 200));
        return DIM + "\u2500".repeat(borderWidth) + ANSI_RESET;
    }

    /**
     * Queue previews no longer occupy JLine's post area. The live status bar owns
     * queue counts and enqueue/dequeue acknowledgements are transcript events.
     */
    static String buildPostWithQueue() {
        return "";
    }

    /** Clear transient slash-completion rows without reserving permanent post rows. */
    private static void setBottomBorderOnly(LineReaderImpl impl) {
        try {
            if (postField == null) return;
            postField.set(impl, (Supplier<AttributedString>) () -> new AttributedString(""));
        } catch (Exception ignored) {
        }
    }

    static void refreshPostDisplay(LineReader reader) {
        if (reader instanceof LineReaderImpl impl) {
            updatePostDisplay(impl);
        }
    }

    private static boolean updateManagedCompletion(
            LineReaderImpl impl, List<Candidate> candidates) {
        if (ChatUiSession.current().isClosed()) return false;
        CompletionDisplay display = ChatUiSession.current().completionDisplay;
        if (display == null) return false;

        List<CompletionItem> items = new ArrayList<>(candidates.size());
        for (Candidate candidate : candidates) {
            String value = candidate.displ() != null ? candidate.displ() : candidate.value();
            items.add(new CompletionItem(value, candidate.descr()));
        }

        try {
            // The prompt is anchored to the final row of a restricted scroll region.
            // Any JLine post rows would scroll that transcript, so a managed panel
            // must clear the post before scheduling its own cursor-safe redraw.
            setBottomBorderOnly(impl);
            if (!display.update(List.copyOf(items))) return false;
            impl.unsetOpt(LineReader.Option.AUTO_LIST);
            impl.unsetOpt(LineReader.Option.LIST_AMBIGUOUS);
            impl.unsetOpt(LineReader.Option.AUTO_MENU);
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static void clearManagedCompletion() {
        if (ChatUiSession.current().isClosed()) return;
        CompletionDisplay display = ChatUiSession.current().completionDisplay;
        if (display == null) return;
        try {
            display.update(List.of());
        } catch (RuntimeException ignored) {
            // Completion cleanup must never block ACCEPT_LINE.
        }
    }

    private static void redisplayWithContent(LineReaderImpl impl) {
        // JLine itself redraws after a SELF_INSERT widget returns. Calling
        // REDISPLAY here would re-enter the widget while its buffer/cursor state
        // is still being updated, which can make printable keys disappear. Keep
        // the explicit repaint for out-of-band completion/activity changes only.
        if (IN_INPUT_WIDGET.get()) {
            return;
        }
        // Cursor-addressed content rendering moves the physical cursor outside
        // JLine's cached display model. Clear first so REDISPLAY must repaint the
        // prompt and restore the actual editing cursor instead of becoming a no-op.
        impl.callWidget(LineReader.CLEAR);
        redrawContentView();
        impl.callWidget(LineReader.REDISPLAY);
    }

    /**
     * Updates slash completion after an input edit. Managed standard chat sends
     * candidates to its fixed activity panel; other readers use JLine's
     * {@code post} field as a compatibility fallback.
     * <p>
     * IMPORTANT: All strings containing ANSI escape codes must be wrapped
     * via {@link AttributedString#fromAnsi} — the plain constructor treats
     * escape bytes as literal characters, inflating the measured width and
     * causing cursor mis-positioning.
     */
    @SuppressWarnings("unchecked")
    private static void updatePostDisplay(LineReaderImpl impl) {
        if (ChatUiSession.current().isClosed()) return;
        try {
            if (postField == null && ChatUiSession.current().completionDisplay == null) return;
            String buf = impl.getBuffer().toString();

            // No slash prefix: restore the activity panel and clear transient post rows.
            if (buf.isEmpty() || !buf.startsWith("/")) {
                if (updateManagedCompletion(impl, List.of())) return;
                setBottomBorderOnly(impl);
                redisplayWithContent(impl);
                return;
            }

            // Gather candidates
            List<Candidate> candidates = new ArrayList<>();
            Completer completer = impl.getCompleter();
            if (completer == null) return;
            completer.complete(impl, impl.getParser().parse(buf, buf.length()), candidates);

            if (candidates.isEmpty()) {
                // No matches: remove transient completion rows and restore activity.
                if (updateManagedCompletion(impl, List.of())) return;
                setBottomBorderOnly(impl);
                redisplayWithContent(impl);
                return;
            }

            if (updateManagedCompletion(impl, candidates)) return;

            String bottomBorder = buildBottomBorder();
            int total = candidates.size();
            int showing = Math.min(total, MAX_DISPLAY_CANDIDATES);

            // Find longest name for column alignment
            int maxCmd = 0;
            for (int i = 0; i < showing; i++) {
                Candidate c = candidates.get(i);
                int len = (c.displ() != null ? c.displ() : c.value()).length();
                if (len > maxCmd) maxCmd = len;
            }

            // Build display: bottom border first, then candidates below
            StringBuilder sb = new StringBuilder();
            sb.append(bottomBorder);

            for (int i = 0; i < showing; i++) {
                Candidate c = candidates.get(i);
                String name = c.displ() != null ? c.displ() : c.value();
                String desc = c.descr();
                sb.append('\n').append("  ").append(name);
                if (desc != null && !desc.isEmpty()) {
                    int pad = maxCmd - name.length() + 2;
                    for (int p = 0; p < pad; p++) sb.append(' ');
                    sb.append("\u2014 ").append(desc);
                }
            }
            if (total > showing) {
                sb.append('\n').append("  ... and ").append(total - showing).append(" more");
            }

            // fromAnsi() so JLine correctly measures visible width
            AttributedString postContent = AttributedString.fromAnsi(sb.toString());
            postField.set(impl, (Supplier<AttributedString>) () -> postContent);
            redisplayWithContent(impl);
        } catch (Exception ignored) {
            // Never let completion display break typing
        }
    }
}
