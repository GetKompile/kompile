package ai.kompile.cli.main.chat;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.agent.SubagentSessionTally;
import ai.kompile.cli.main.chat.config.SubagentHarnessConfig;
import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolExecutionException;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.mcp.stdio.TaskLineage;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Small, model-free CLI grammar and bounded report presenter. No source reads. */
public final class DashboardCommands {
    private DashboardCommands() { }

    public static final List<String> TOPICS = List.of("summary", "tools", "judge", "tests", "disk", "messages",
            "crawl", "graph", "tokens", "tasks", "processes", "timeline");
    private static final Set<String> CONTROLS = Set.of("refresh", "reload", "show", "on", "hide", "off", "status");
    private static final int MAX_LINES = 100;
    private static final int MAX_CHARS = 16_000;
    public static final String DISCOVERY = "Reports: /dashboard <topic> [filters] — topics: summary tools judge tests\n"
            + "         disk messages crawl graph tokens tasks processes (aliases: /dashboard-<topic>)\n"
            + "Timeline: /dashboard timeline [session:ID run:ID kind:TYPE] | next | inspect:EVENT_ID | follow | stop\n"
            + "          (aliases: /timeline, /dashboard-timeline) — tokens [from:ISO to:ISO | last N days] projects token usage\n"
            + "Tokens: /dashboard tokens [last N days] — project total for the window (default last 7 days), then the tool breakdown\n"
            + "Controls: /dashboard refresh|show|hide|status (aliases: reload|on|off)\n"
            + "Filters: session:ID tool:NAME call:ID offset:N last 2 hours; offset is tool-token rows only.";

    public record Request(String topic, String control, String question, String sessionId) {
        public ObjectNode insightsArguments(ObjectMapper mapper) {
            ObjectNode args = mapper.createObjectNode();
            args.put("topic", topic.equals("summary") ? "overview" : topic.equals("tokens") ? "tools" : topic);
            args.put("question", question);
            return args;
        }
        public String scope() {
            return switch (topic) {
                case "tests" -> "tests: project + global milestones (not session-filtered)";
                case "crawl" -> "crawl: current project / configured backend (not session-filtered)";
                case "graph" -> "graph: current state, current project / configured backend (not historical/session-filtered)";
                case "disk" -> "disk: current ~/.kompile sizes and free space; current state, not a time window or session";
                case "messages" -> "messages: the project edit-coordinator mailbox — pending now, acked in the window; "
                        + (sessionId != null ? "session " + sessionId : "session:ID scopes to sender/target");
                case "summary" -> "tools/judge: " + sessionScope() + "; tests: project + global; crawl: project/backend; "
                        + "graph: current state; disk: home sizes; messages: project mailbox";
                case "processes" -> "processes: current chat and shared processes, as provided by /processes";
                case "timeline" -> "timeline: session activity journal" + (sessionId != null ? " " + sessionId : "");
                default -> topic + ": " + sessionScope();
            };
        }
        private String sessionScope() {
            return sessionId != null ? "session " + sessionId : topic.equals("tasks")
                    ? "current transcript session" : "current session (and parent where available)";
        }
    }

    public static Request parse(String command, String arguments) {
        String name = command == null ? "" : command.toLowerCase(Locale.ROOT);
        String rest = arguments == null ? "" : arguments.trim();
        if (rest.length() > 4096) throw new IllegalArgumentException("Dashboard arguments exceed 4096 characters; narrow the query.");
        String topic;
        if (name.equals("/dashboard") || name.equals("/dashboard-summary")) {
            // Collapsed grammar: the first word is a topic, a control, or the start of a summary question.
            String first = rest.isEmpty() ? "" : rest.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
            if (!rest.isEmpty() && CONTROLS.contains(rest.toLowerCase(Locale.ROOT))) {
                return new Request(null, rest.toLowerCase(Locale.ROOT), "", null);
            }
            if (TOPICS.contains(first)) {
                topic = first;
                rest = rest.length() == first.length() ? "" : rest.substring(first.length()).trim();
            } else {
                topic = "summary";
            }
        } else {
            topic = name.replaceFirst("^/dashboard-", "");
            if (!TOPICS.contains(topic)) throw new IllegalArgumentException("Unknown dashboard topic: " + topic);
        }
        if (topic.equals("timeline")) return new Request("timeline", null, rest, null);
        Map<String, String> selectors = new LinkedHashMap<>();
        for (String word : rest.split("\\s+")) {
            int colon = word.indexOf(':');
            if (colon < 0) continue;
            String key = word.substring(0, colon);
            String value = word.substring(colon + 1);
            if (!Set.of("session", "tool", "call", "offset").contains(key) || value.isEmpty()) {
                throw new IllegalArgumentException("Unknown or empty dashboard selector: " + word);
            }
            String previous = selectors.putIfAbsent(key, value);
            if (previous != null && !previous.equals(value)) {
                throw new IllegalArgumentException("Conflicting " + key + " selectors; provide one exact value.");
            }
            if (!key.equals("session") && !Set.of("tools", "tokens").contains(topic)) {
                throw new IllegalArgumentException(key + ": is supported only by /dashboard-tools or /dashboard-tokens.");
            }
            if (key.equals("offset")) {
                try {
                    if (!value.matches("[0-9]+")) throw new NumberFormatException();
                    if (Integer.parseInt(value) < 0) throw new NumberFormatException();
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("offset:N must be a nonnegative integer (tool-token rows only).");
                }
            }
        }
        if (selectors.containsKey("session") && Set.of("tests", "crawl", "graph", "processes", "disk").contains(topic)) {
            throw new IllegalArgumentException(topic + " does not support session: filtering; " + new Request(topic, null, "", null).scope());
        }
        if (Set.of("tasks", "processes", "disk").contains(topic) && !rest.isEmpty()
                && !(topic.equals("tasks") && rest.equals("session:" + selectors.get("session")))) {
            throw new IllegalArgumentException(topic + " supports " + (topic.equals("tasks") ? "only session:ID" : "no selectors or time windows") + ".");
        }
        String question = rest;
        if (Set.of("summary", "tools", "tokens", "judge").contains(topic) && !selectors.containsKey("session")) {
            if (rest.toLowerCase(Locale.ROOT).contains("all sessions")) {
                throw new IllegalArgumentException("Use session:ID for an explicit session; dashboard reports default to the current session.");
            }
            question = "this session " + question;
        }
        if (topic.equals("tokens") || selectors.containsKey("tool") || selectors.containsKey("call") || selectors.containsKey("offset")) {
            question = "tokens " + question;
        }
        return new Request(topic, null, question.trim(), selectors.get("session"));
    }

    /** A rendered report plus the owner call that produced it (the terminal's dashboard panel records it). */
    public record Report(String text, ObjectNode args, ToolResult result) { }

    /** The read-only owner a topic's report comes from. */
    public static String ownerTool(Request request) {
        return request.topic().equals("tasks") ? "todoread" : "insights";
    }

    /**
     * Every {@code /dashboard} topic except timeline, processes and the panel controls, shared by
     * the terminal and the web chat: the discovery line for summary, the project token totals for
     * tokens, then {@code tool}'s answer ({@link #ownerTool}), which checks permission and scoping.
     */
    public static Report report(Request request, String arguments, CliTool tool, ToolContext context,
                                Path conversationsRoot) throws ToolExecutionException {
        StringBuilder text = new StringBuilder();
        if (request.topic().equals("summary")) text.append(DISCOVERY).append('\n');
        if (request.topic().equals("tokens")) {
            context.checkPermission("read", "Read project token usage");
            text.append(projectTokenTotals(conversationsRoot, context.getWorkingDirectory(), arguments,
                    request.sessionId(), context.getSessionId())).append('\n').append("Tool breakdown\n");
        }
        ObjectNode args = request.topic().equals("tasks") ? JsonUtils.standardMapper().createObjectNode()
                : request.insightsArguments(JsonUtils.standardMapper());
        if (request.topic().equals("tasks") && request.sessionId() != null) args.put("session_id", request.sessionId());
        ToolResult result = tool.execute(args, context);
        if (request.topic().equals("tasks")) {
            // Subagent work never enters the todo list: list the runs this chat launched.
            String runs = SubagentRunsReport.render(TaskLineage.registry(context.getWorkingDirectory()).listAll(),
                    request.sessionId() != null ? request.sessionId() : context.getSessionId(), Instant.now());
            text.append(tasksReport(request, result, runs));
        } else {
            text.append(present(request, (result.isError() ? "Report unavailable: " : "") + result.getOutput()));
        }
        return new Report(text.toString(), args, result);
    }

    /**
     * Every chat journaled for {@code project} over the "last N unit" window in {@code arguments}
     * (default last 7 days), or with {@code sessionFilter} that chat and the subagents it launched,
     * then that session's (else {@code chatSessionId}'s) subagent session total against its limit.
     */
    static String projectTokenTotals(Path conversationsRoot, Path project, String arguments,
                                     String sessionFilter, String chatSessionId) {
        Instant to = Instant.now();
        Instant from = DashboardTimelineCommands.relativeWindow(arguments == null ? "" : arguments.strip()).from();
        if (from == null) from = to.minus(Duration.ofDays(7));
        String projectPath = project.toAbsolutePath().normalize().toString();
        TokenUsageJournal.Scan scan = TokenUsageJournal.read(conversationsRoot, projectPath, from, to);
        String tallySession = sessionFilter != null ? sessionFilter : chatSessionId;
        return TokenUsageTimelineReport.projectTotals(scan, projectPath, from, to, ZoneId.systemDefault(), sessionFilter)
                + TokenUsageTimelineReport.subagentSessionTotal(tallySession,
                SubagentSessionTally.billedFor(tallySession),
                SubagentHarnessConfig.load().defaultSessionTokenBudget());
    }

    /**
     * The {@code /dashboard-tasks} body shared by the terminal and the web chat: the owner's
     * counts, the todoread page, then the runs the chat launched ({@link SubagentRunsReport}
     * output, empty when none), since subagent work never enters the todo list.
     */
    public static String tasksReport(Request request, ToolResult result, String runs) {
        Map<String, Object> meta = result.getMetadata();
        String coverage = meta != null && meta.containsKey("total")
                ? "Coverage: " + meta.get("total") + " tasks; pending " + meta.get("pending")
                        + ", in progress " + meta.get("inProgress") + ", completed " + meta.get("completed")
                        + " (owner counts, before display limits).\n"
                : "";
        String body = present(request, coverage + (result.isError() ? "Report unavailable: " : "") + result.getOutput());
        return runs == null || runs.isEmpty() ? body : body + "\n" + runs;
    }

    /** Put scope/coverage before detail, and explicitly disclose every presenter cut. */
    public static String present(Request request, String output) {
        List<String> lines = List.of((output == null ? "No report returned." : output).split("\\R", -1));
        StringBuilder text = new StringBuilder("Scope: ").append(clean(request.scope())).append('\n');
        List<String> coverage = lines.stream().filter(DashboardCommands::isCoverage).toList();
        if (coverage.isEmpty()) text.append("Coverage: source-reported snapshot only; missing data is not extrapolated.\n");
        java.util.ArrayList<String> ordered = new java.util.ArrayList<>(coverage);
        lines.stream().filter(line -> !isCoverage(line)).forEach(ordered::add);
        int shown = 0;
        boolean cut = false;
        for (String line : ordered) {
            if (shown >= MAX_LINES || text.length() + line.length() + 1 > MAX_CHARS) { cut = true; break; }
            // Strip terminal controls, preserving printable text and tabs used by source tables.
            text.append(clean(line)).append('\n');
            shown++;
        }
        if (cut) text.append("[Dashboard display bounded: detail omitted; refine filters/time window")
                .append(Set.of("tools", "tokens").contains(request.topic()) ? " or use offset:N for tool-token rows" : "")
                .append(". Coverage above describes the source scan, not just displayed rows.]\n");
        return text.toString();
    }

    private static String clean(String text) {
        return text.replaceAll("\\x1B\\[[0-?]*[ -/]*[@-~]", "")
                .replaceAll("[\\p{Cc}&&[^\\t]]", "");
    }

    private static boolean isCoverage(String line) {
        String lower = line.toLowerCase(Locale.ROOT);
        return lower.startsWith("coverage:") || lower.startsWith("totals include") || lower.startsWith("truncated journal:")
                || lower.startsWith("token coverage") || lower.startsWith("rows are limited")
                || lower.startsWith("no tool usage journal") || lower.startsWith("warning:")
                || lower.startsWith("read the ") || lower.contains("older records are not counted")
                || lower.contains("could not be read") || lower.startsWith("no judge log")
                || lower.startsWith("no tool-call index") || lower.startsWith("no tool calls are indexed")
                || lower.startsWith("recorded by:") || lower.contains("insights.json");
    }
}
