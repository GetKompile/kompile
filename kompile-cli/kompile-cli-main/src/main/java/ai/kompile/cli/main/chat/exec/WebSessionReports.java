package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.AgentBroadcastManager;
import ai.kompile.cli.main.chat.ChatDiffsCommand;
import ai.kompile.cli.main.chat.ChatHistory;
import ai.kompile.cli.main.chat.ChatListings;
import ai.kompile.cli.main.chat.ChatMemory;
import ai.kompile.cli.main.chat.ScheduledLoopManager;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.agent.CustomAgentLoader;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.mcp.McpConfigStore;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.AsciiRenderer;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.roles.RoleConfig;
import ai.kompile.cli.main.chat.roles.RoleManager;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistryFactory;
import ai.kompile.cli.main.chat.workflow.WorkflowSessionContext;
import ai.kompile.cli.main.coordination.CoordinationMessage;
import ai.kompile.cli.main.coordination.CoordinationStateManager;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Browser adapters for the terminal's session reports, agent listings and agent broadcasts.
 * Each answers from the owner the terminal command reads, keyed by the web chat's session id;
 * the listings share {@link ChatListings} with the terminal, rendered without colour.
 */
public final class WebSessionReports {
    private WebSessionReports() { }

    /** The browser shows the newest part of a long transcript; the whole file stays on disk. */
    static final int MAX_TRANSCRIPT_CHARS = 64 * 1024;
    private static final TerminalRenderer PLAIN = new TerminalRenderer(false);

    private static AsciiRenderer ascii() { return new AsciiRenderer(PLAIN, 120); }

    /** {@code /diffs [count]}: this chat's recent edit calls, newest first. */
    public static WebCommandResolver.Resolution diffs(String arguments, String sessionId) {
        StringBuilder text = new StringBuilder();
        new ChatDiffsCommand(PLAIN).show(arguments, sessionId, line -> text.append(line).append('\n'));
        String body = text.toString().stripTrailing();
        return outcome(!body.equals(ChatDiffsCommand.USAGE), "/diffs", body);
    }

    /** {@code /conversations} and {@code /sessions}: every saved chat, this one marked. */
    public static WebCommandResolver.Resolution conversations(String command, String arguments, String sessionId) {
        if (!blank(arguments)) return outcome(false, command, "Usage: " + command + " (no arguments)");
        List<ChatHistory.ConversationSummary> saved = ChatHistory.listConversations();
        String text = ChatListings.conversations(saved, sessionId, PLAIN, ascii());
        return outcome(true, command, saved.isEmpty() ? text
                : text + "\n\nOpen one from the chat list, or resume it in a terminal: kompile chat --resume <session-id>");
    }

    /** {@code /transcript} and {@code /history}: this chat's saved transcript, the newest part when long. */
    public static WebCommandResolver.Resolution transcript(String command, String arguments, String sessionId) {
        if (!blank(arguments)) return outcome(false, command, "Usage: " + command + " (no arguments)");
        if (!BackgroundProcessManager.isSafeSessionId(sessionId)) {
            return outcome(false, command, command + " needs this chat's session id; nothing was read.");
        }
        ChatHistory history = new ChatHistory(sessionId);
        try {
            String transcript = history.readTranscript();
            if (transcript == null || transcript.isBlank()) return outcome(true, command, "Transcript is empty.");
            if (transcript.length() <= MAX_TRANSCRIPT_CHARS) return outcome(true, command, transcript);
            return outcome(true, command, "Showing the last " + MAX_TRANSCRIPT_CHARS / 1024 + " KiB of "
                    + transcript.length() + " characters; the full transcript is " + history.getTranscriptFile() + "\n…"
                    + transcript.substring(transcript.length() - MAX_TRANSCRIPT_CHARS));
        } catch (IOException e) {
            return outcome(false, command, "Error reading transcript: " + e.getMessage());
        }
    }

    /** {@code /recall <query>}: MEMORY.md, previous conversations and RAG documents, as the terminal searches. */
    public static WebCommandResolver.Resolution recall(String arguments, String sessionId, Path directory) {
        String query = arguments == null ? "" : arguments.strip();
        if (query.isEmpty()) {
            return outcome(false, "/recall", "Usage: /recall <query>\n"
                    + "Search across MEMORY.md, previous conversations, and RAG documents.");
        }
        if (directory == null) return outcome(false, "/recall", "/recall needs this chat's workspace; nothing was searched.");
        return outcome(true, "/recall", new ChatMemory(null, sessionId, true, directory).search(query));
    }

    /**
     * {@code /tools} and {@code /local-tools}: the built-in tools this chat's agent may call, from
     * the registry a run builds, and the MCP servers whose tools join when a run starts them.
     */
    public static WebCommandResolver.Resolution tools(String command, String arguments, String sessionId,
                                                      Path directory, ToolContext principal, ChatConfig config) {
        if (!blank(arguments)) return outcome(false, command, "Usage: " + command + " (no arguments)");
        if (directory == null || principal == null || principal.getAgent() == null) {
            return outcome(false, command, command + " needs this chat's workspace and agent; nothing was listed.");
        }
        AgentConfig agent = principal.getAgent();
        return outcome(true, command, ChatListings.tools(toolsFor(agent, sessionId, directory, config), agent.getName(), ascii())
                + "\n\n" + mcpServers(directory) + "\nInvoke one directly with /tool <name> [json].");
    }

    /**
     * The MCP servers a run would start, from the workspace's and user's MCP configuration. Their tools
     * are only known once a run starts them, so between runs the servers are named, not started.
     */
    static String mcpServers(Path directory) {
        try {
            Map<String, McpConfigStore.ConfiguredServer> servers = new McpConfigStore(directory).effectiveServers(true);
            if (servers.isEmpty()) return "No MCP servers are configured for this workspace.";
            return "MCP servers (their tools load when a run starts them): " + servers.values().stream()
                    .map(server -> server.name() + " (" + server.scope().name().toLowerCase(Locale.ROOT)
                            + (server.config().path("enabled").asBoolean(true) ? "" : ", disabled") + ")")
                    .collect(Collectors.joining(", "));
        } catch (IOException | RuntimeException unreadable) {
            return "MCP servers could not be read: " + unreadable.getMessage();
        }
    }

    /** {@code /agents} and {@code /local-agents}: primary agents and subagents, then the session's workflow team. */
    public static WebCommandResolver.Resolution agents(String command, String arguments, String sessionId,
                                                       Path directory, ToolContext principal, ChatConfig config) {
        if (!blank(arguments)) return outcome(false, command, "Usage: " + command + " (no arguments)");
        if (directory == null) return outcome(false, command, command + " needs this chat's workspace; nothing was listed.");
        WorkflowSessionContext team = null;
        try {
            if (BackgroundProcessManager.isSafeSessionId(sessionId)) team = WorkflowSessionContext.recorded(sessionId, directory);
        } catch (IOException | RuntimeException unavailable) {
            // An unreadable team record leaves the registry listing; the run reports the team itself.
        }
        String active = principal == null || principal.getAgent() == null ? null : principal.getAgent().getName();
        return outcome(true, command, ChatListings.agents(registry(directory), active, team, config, PLAIN, ascii())
                + "\n\nSwitch with /role <name> (the session's role selects its agent).");
    }

    /**
     * {@code /status}: this chat's mode, route, agent, role, planning, transcript and tool count, and
     * the memory status. Context usage reads the running loop, so {@code /status context} is answered
     * during a live run (and the chat's context meter shows it between runs).
     */
    public static WebCommandResolver.Resolution status(String arguments, String sessionId, Path directory,
                                                       ToolContext principal, ChatConfig config,
                                                       ChatSessionStateStore store) {
        String rest = arguments == null ? "" : arguments.strip();
        if (rest.equalsIgnoreCase("context")) {
            return new WebCommandResolver.Resolution(WebCommandResolver.Status.LIVE_SESSION_REQUIRED, "/status",
                    "/status context reads the running loop's conversation ledger: send it while the agent is working."
                            + " Between runs, the chat's context meter shows the last run's usage. Nothing was read.", null);
        }
        if (!rest.isEmpty()) return outcome(false, "/status", "Usage: /status [context]");
        if (directory == null) return outcome(false, "/status", "/status needs this chat's workspace; nothing was read.");
        Map<String, String> status = new LinkedHashMap<>();
        status.put("Mode", "local (web harness; one run per message)");
        if (config != null) {
            status.put("Provider", config.getProvider());
            status.put("Model", config.getModel());
        }
        status.put("Session", sessionId);
        AgentConfig agent = principal == null ? null : principal.getAgent();
        status.put("Local agent", agent == null ? "unavailable" : agent.getName());
        if (BackgroundProcessManager.isSafeSessionId(sessionId)) {
            String role = store.loadRole(sessionId, directory);
            status.put("Role", role == null || role.isBlank() ? "none" : role);
            status.put("Planning mode", store.loadPlanMode(sessionId, directory) ? "on" : "off");
            status.put("Transcript", new ChatHistory(sessionId).getTranscriptFile().toString());
        }
        status.put("Working dir", directory.toString());
        if (agent != null) status.put("Local tools", toolsFor(agent, sessionId, directory, config).size() + " available");
        status.put("Context", "/status context during a run; the context meter between runs");
        return outcome(true, "/status", ascii().panel("Status", ascii().keyValueList(status)) + "\n\n"
                + new ChatMemory(null, sessionId, true, directory).getStatus());
    }

    /** {@code /message-broadcast <message>}: queue the message for every other active agent on this machine. */
    public static WebCommandResolver.Resolution messageBroadcast(String arguments, String sessionId, Path directory) {
        String message = arguments == null ? "" : arguments.strip();
        if (message.isEmpty()) {
            return outcome(false, "/message-broadcast", "Usage: /message-broadcast <message>\n"
                    + "Queue a message for every other active agent on this machine.");
        }
        if (directory == null || !BackgroundProcessManager.isSafeSessionId(sessionId)) {
            return outcome(false, "/message-broadcast", "/message-broadcast needs this chat's session and workspace; nothing was sent.");
        }
        return outcome(true, "/message-broadcast", broadcast(message, sessionId, directory, "Broadcast queued for "));
    }

    /**
     * {@code /loop-broadcast}: the session's broadcast loops, in the file the terminal schedules from.
     * A web chat keeps no process to fire them on a cadence, so they fire while the session is open
     * in a terminal; {@code run <id>} broadcasts the loop's message now.
     */
    public static WebCommandResolver.Resolution loopBroadcast(String arguments, String sessionId, Path directory) {
        String command = "/loop-broadcast";
        if (directory == null || !BackgroundProcessManager.isSafeSessionId(sessionId)) {
            return outcome(false, command, command + " needs this chat's session and workspace; nothing was changed.");
        }
        String input = arguments == null ? "" : arguments.strip();
        StringBuilder fired = new StringBuilder();
        ScheduledLoopManager loops = new ScheduledLoopManager(message ->
                fired.append(broadcast(message, sessionId, directory, "Broadcast loop fired; queued for ")),
                ScheduledLoopManager.stateFileForBroadcasts(sessionId));
        try {
            String[] operation = input.split("\\s+", 2);
            String verb = input.isEmpty() ? "list" : operation[0].toLowerCase(Locale.ROOT);
            String rest = operation.length > 1 ? operation[1].strip() : "";
            switch (verb) {
                case "list", "status" -> {
                    if (loops.list().isEmpty()) return outcome(true, command, "No broadcast loops.\n" + LOOP_USAGE);
                    return outcome(true, command, "Broadcast Loops\n" + loops.list().stream()
                            .map(loop -> "  " + ScheduledLoopManager.formatLoop(loop)).collect(Collectors.joining("\n"))
                            + "\n  Each fire sends the message to every other active agent on this machine via the"
                            + " edit-coordinator mailbox; scoped to this conversation. Loops fire on their cadence while"
                            + " this session is open in a terminal; /loop-broadcast run <id> sends one now.");
                }
                case "pause", "resume", "remove", "delete", "stop", "run", "now" -> {
                    if (rest.isEmpty()) return outcome(false, command, LOOP_USAGE);
                    boolean changed = switch (verb) {
                        case "pause" -> loops.pause(rest);
                        case "resume" -> loops.resume(rest);
                        case "run", "now" -> loops.runNow(rest);
                        default -> loops.remove(rest);
                    };
                    if (!changed) return outcome(false, command, "Broadcast loop not found or invalid state: " + rest);
                    String label = switch (verb) {
                        case "pause" -> "paused";
                        case "resume" -> "resumed";
                        case "run", "now" -> "started";
                        default -> "removed";
                    };
                    return outcome(true, command, "Broadcast loop " + label + ": " + rest
                            + (fired.isEmpty() ? "" : "\n" + fired));
                }
                case "clear" -> {
                    if (!rest.isEmpty()) return outcome(false, command, LOOP_USAGE);
                    int cleared = loops.clear();
                    return outcome(true, command, "Cleared " + cleared + " broadcast loop" + (cleared == 1 ? "." : "s."));
                }
                default -> {
                    // add, or the shorthand /loop-broadcast 5m message
                    String spec = verb.equals("add") ? rest : input;
                    ScheduledLoopManager.ScheduledLoop loop = createLoop(loops, spec);
                    if (loop == null) return outcome(false, command, "Invalid loop schedule or empty message.\n" + LOOP_USAGE);
                    return outcome(true, command, "Scheduled broadcast loop [" + loop.getId() + "] "
                            + loop.getFormattedInterval() + "\n  " + loop.getPrompt());
                }
            }
        } finally {
            loops.shutdown();
        }
    }

    static final String LOOP_USAGE = "  /loop-broadcast add <5m|2h30m> <message>\n"
            + "  /loop-broadcast add cron <min hour dom mon dow> -- <message>\n"
            + "  /loop-broadcast list | clear | pause <id> | resume <id> | run <id> | remove <id>";

    private static ScheduledLoopManager.ScheduledLoop createLoop(ScheduledLoopManager loops, String spec) {
        if (spec.startsWith("cron ")) {
            String cronAndMessage = spec.substring(5).strip();
            int separator = cronAndMessage.indexOf(" -- ");
            if (separator < 0) return null;
            return loops.create(cronAndMessage.substring(0, separator).strip(), cronAndMessage.substring(separator + 4).strip());
        }
        String[] parts = spec.split("\\s+", 2);
        if (parts.length < 2 || parts[1].isBlank()) return null;
        return loops.create(parts[0], parts[1].strip());
    }

    /** One broadcast from this web session, as the terminal's {@link AgentBroadcastManager} sends it. */
    private static String broadcast(String message, String sessionId, Path directory, String lead) {
        CoordinationStateManager coordinator = CoordinationStateManager.forCli(directory);
        try {
            List<CoordinationMessage> delivered = coordinator.relayBroadcast(sessionId,
                    AgentBroadcastManager.MESSAGE_KIND, message, sessionId);
            if (delivered.isEmpty()) return "No other active agents to receive the broadcast.";
            return lead + delivered.size() + " agent" + (delivered.size() == 1 ? "" : "s") + " ("
                    + delivered.stream().map(CoordinationMessage::getTargetSessionId).collect(Collectors.joining(", "))
                    + ")\n  " + message;
        } catch (IllegalArgumentException invalid) {
            return "Broadcast failed: " + invalid.getMessage();
        } finally {
            coordinator.shutdown();
        }
    }

    /** The agent registry a run builds: built-ins, the project's custom agents and its roles. */
    private static AgentRegistry registry(Path directory) {
        AgentRegistry agents = new AgentRegistry();
        new CustomAgentLoader(directory).loadAll().values().forEach(agents::register);
        for (RoleConfig role : new RoleManager(directory).getAllRoles()) agents.registerRole(role);
        return agents;
    }

    /**
     * Built-in tools {@code agent} may call, from a registry wired as a run wires it (no MCP bundles).
     * Its process manager only wires the process tools; under its own id it never touches the
     * session's processes, including those of a live run in this JVM.
     */
    private static List<CliTool> toolsFor(AgentConfig agent, String sessionId, Path directory, ChatConfig config) {
        try (BackgroundProcessManager processes = new BackgroundProcessManager("web-tools-listing", directory)) {
            return ToolRegistryFactory.create(JsonUtils.standardMapper(), "", registry(directory), new PermissionService(),
                    PLAIN, processes, config, new RoleManager(directory)).getToolsForAgent(agent);
        }
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }

    private static WebCommandResolver.Resolution outcome(boolean ok, String command, String text) {
        return new WebCommandResolver.Resolution(ok ? WebCommandResolver.Status.COMPLETED
                : WebCommandResolver.Status.INVALID, command, text, null);
    }
}
