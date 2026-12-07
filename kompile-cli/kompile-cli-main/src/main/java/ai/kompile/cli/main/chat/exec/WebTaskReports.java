package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.ChatCommandRouter;
import ai.kompile.cli.main.chat.DashboardCommands;
import ai.kompile.cli.main.chat.DashboardTimelineCommands;
import ai.kompile.cli.main.chat.activity.ActivityIdentity;
import ai.kompile.cli.main.chat.activity.ActivityStorage;
import ai.kompile.cli.main.chat.activity.SessionTimelineCursor;
import ai.kompile.cli.main.chat.activity.SessionTimelineQuery;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.chat.agent.SubagentBreakdown;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.tools.InsightsTool;
import ai.kompile.cli.main.chat.tools.ProgressTool;
import ai.kompile.cli.main.chat.tools.TodoReadTool;
import ai.kompile.cli.main.chat.tools.TodoWriteTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolExecutionException;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.usage.UsageCostCommand;
import ai.kompile.cli.mcp.stdio.TaskLineage;
import ai.kompile.cli.mcp.stdio.TaskRecord;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Browser adapters for the read-only task, progress and subagent reports. Each answers from the
 * same owner the terminal command reads ({@link ProgressTool}, {@link TodoWriteTool},
 * {@code todoread}, the task lineage and {@link SubagentBreakdown}), keyed by the web chat's
 * session id, which is the session its runs record under. None reaches a model.
 */
public final class WebTaskReports {
    private WebTaskReports() { }

    /** {@code /progress-reports [n]} and {@code /progress-reports-subagents [n]}. */
    public static WebCommandResolver.Resolution progressReports(String arguments, String sessionId, boolean subagentsOnly) {
        String command = subagentsOnly ? "/progress-reports-subagents" : "/progress-reports";
        ProgressTool.CommandResult result = ProgressTool.command(arguments, sessionId, subagentsOnly);
        return outcome(result.valid(), command, result.text());
    }

    /**
     * {@code /todos}, {@code /todos-ongoing}, {@code /todos-completed}, {@code /todos-canceled}, and
     * {@code /todos done|cancel|reopen|start <id>} (the terminal's edit, through todowrite with this
     * chat's permissions). Every outcome carries the session's tasks as {@code data.items} so the
     * browser can render a task panel without parsing text.
     */
    public static WebCommandResolver.Resolution todos(String name, String arguments, String sessionId, Path directory,
                                                      ToolContext principal) {
        String command = "/" + name;
        if (directory == null) return outcome(false, command, command + " needs this chat's workspace; no tasks were read.");
        String filter = name.startsWith("todos-") ? name.substring("todos-".length()) : "";
        String edited = null;
        if (arguments != null && !arguments.isBlank()) {
            if (!filter.isEmpty()) return outcome(false, command, "Usage: " + command + " (no arguments); no tasks were read.");
            if (principal == null) return outcome(false, command, "/todos edits need this chat's agent; no task was changed.");
            TodoWriteTool.UserEdit edit = TodoWriteTool.userEdit(arguments, principal);
            if (!edit.applied()) return outcome(false, command, edit.text());
            edited = edit.text();
        }
        List<TodoWriteTool.TodoItem> todos = TodoWriteTool.getTodos(sessionId, directory);
        List<TodoWriteTool.TodoItem> shown = TodoWriteTool.view(todos, filter);
        String text = todos.isEmpty() ? "No tasks in the current session."
                : shown.isEmpty() ? "No " + filter + " tasks in the current session."
                : new TerminalRenderer(false).renderTodoList(shown);
        if (edited != null) text = edited + "\n" + text;
        return new WebCommandResolver.Resolution(WebCommandResolver.Status.COMPLETED, command, text, null,
                todoData(filter, todos));
    }

    /** The session's whole list (the filter only narrows the text), in list order. */
    private static ObjectNode todoData(String filter, List<TodoWriteTool.TodoItem> todos) {
        ObjectNode data = JsonUtils.standardMapper().createObjectNode().put("menu", "todos").put("filter", filter);
        var items = data.putArray("items");
        for (TodoWriteTool.TodoItem item : todos) {
            items.addObject().put("id", item.id).put("subject", item.subject).put("status", item.status)
                    .put("priority", item.priority);
        }
        return data;
    }

    /**
     * {@code /dashboard [topic]} and {@code /dashboard-<topic>}: the same report body the terminal
     * prints ({@link DashboardCommands#report}), from the same owners, for this chat's session.
     * Processes come from {@code processes} (the between-runs /processes answer); the panel
     * controls drive the terminal's dashboard panel, which the web chat has none of.
     */
    public static WebCommandResolver.Resolution dashboard(String name, String arguments, String sessionId,
                                                          Path directory, ToolContext principal,
                                                          Supplier<WebCommandResolver.Resolution> processes) {
        String command = "/" + name;
        DashboardCommands.Request request;
        try {
            request = DashboardCommands.parse(command, arguments);
        } catch (IllegalArgumentException invalid) {
            return outcome(false, command, invalid.getMessage());
        }
        if (request.control() != null) {
            return outcome(false, command, "Dashboard " + request.control() + " controls the terminal's dashboard panel;"
                    + " the web chat has none, so nothing was changed. Use /dashboard <topic> for a report.");
        }
        if (request.topic().equals("timeline")) {
            return timeline(command, request.question(), sessionId, directory, principal);
        }
        if (request.topic().equals("processes")) {
            WebCommandResolver.Resolution answer = processes == null ? null : processes.get();
            if (answer == null) return outcome(false, command, command + " needs this chat's workspace; no report was read.");
            ObjectNode data = JsonUtils.standardMapper().createObjectNode()
                    .put("menu", "dashboard")
                    .put("topic", "processes")
                    .put("scope", request.scope());
            return new WebCommandResolver.Resolution(answer.status(), command, DashboardCommands.present(request,
                    "Coverage: between-runs /processes answer; this session's recorded and shared processes.\n"
                            + answer.text()), null, data);
        }
        if (directory == null || principal == null) {
            return outcome(false, command, command + " needs this chat's workspace and agent; no report was read.");
        }
        CliTool tool = DashboardCommands.ownerTool(request).equals("todoread") ? new TodoReadTool() : new InsightsTool();
        try {
            DashboardCommands.Report report = DashboardCommands.report(request, arguments, tool, principal, conversations());
            boolean ok = !report.result().isError();
            ObjectNode data = ok ? dashboardData(request, report, sessionId, directory) : null;
            return new WebCommandResolver.Resolution(ok ? WebCommandResolver.Status.COMPLETED
                    : WebCommandResolver.Status.INVALID, command, report.text(), null, data);
        } catch (ToolExecutionException failure) {
            return outcome(false, command, failure.isPermissionDenied()
                    ? "Permission denied: " + failure.getMessage()
                    : "Dashboard report error: " + failure.getMessage());
        } catch (RuntimeException failure) {
            return outcome(false, command, "Dashboard: " + failure.getMessage());
        }
    }

    /** Structured companion data for a /dashboard report (chart, usage, tasks, subagent runs). */
    private static ObjectNode dashboardData(DashboardCommands.Request request, DashboardCommands.Report report,
                                            String sessionId, Path directory) {
        ObjectNode data = JsonUtils.standardMapper().createObjectNode()
                .put("menu", "dashboard")
                .put("topic", request.topic())
                .put("scope", request.scope());
        ToolResult result = report.result();
        if (result.getTitle() != null && !result.getTitle().isBlank()) {
            data.put("headline", result.getTitle());
        }
        Map<String, Object> meta = result.getMetadata();
        if (meta != null) {
            Object chart = meta.get(ToolResult.CHART_METADATA);
            if (chart instanceof JsonNode node) data.set("chart", node);
            Object usage = meta.get("usage");
            if (usage instanceof JsonNode node) data.set("usage", node);
        }
        if (request.topic().equals("tasks")) {
            String targetSession = request.sessionId() != null ? request.sessionId() : sessionId;
            if (meta != null && meta.containsKey("total")) {
                ObjectNode counts = data.putObject("counts");
                putIntIfNumber(counts, "total", meta.get("total"));
                putIntIfNumber(counts, "pending", meta.get("pending"));
                putIntIfNumber(counts, "inProgress", meta.get("inProgress"));
                putIntIfNumber(counts, "completed", meta.get("completed"));
                putIntIfNumber(counts, "cancelled", meta.get("cancelled"));
            }
            List<TodoWriteTool.TodoItem> todos = TodoWriteTool.getTodos(targetSession, directory);
            ArrayNode items = data.putArray("items");
            for (TodoWriteTool.TodoItem item : todos) {
                ObjectNode row = items.addObject()
                        .put("id", item.id == null ? "" : item.id)
                        .put("subject", item.subject == null ? "" : item.subject)
                        .put("status", item.status == null ? "pending" : item.status)
                        .put("priority", item.priority == null ? "medium" : item.priority);
                if (item.updatedAt != null) row.put("updatedAt", item.updatedAt);
            }
            if (targetSession != null && !targetSession.isBlank()) {
                List<TaskRecord> runs = TaskLineage.registry(directory).listAll().stream()
                        .filter(record -> TaskLineage.SUBAGENT_TYPE.equals(record.getTaskType()))
                        .filter(record -> targetSession.equals(record.getParentSessionId()))
                        .sorted(Comparator.comparing(
                                (TaskRecord r) -> r.getStartedAt() != null ? r.getStartedAt() : r.getCreatedAt(),
                                Comparator.nullsLast(Comparator.reverseOrder())))
                        .limit(20)
                        .toList();
                ArrayNode runNodes = data.putArray("subagentRuns");
                for (TaskRecord run : runs) {
                    ObjectNode node = runNodes.addObject()
                            .put("taskId", run.getTaskId() == null ? "" : run.getTaskId())
                            .put("agentName", run.getAgentName() == null ? "" : run.getAgentName())
                            .put("status", run.getStatus() == null ? "unknown"
                                    : run.getStatus().name().toLowerCase(Locale.ROOT));
                    Instant started = run.getStartedAt() != null ? run.getStartedAt() : run.getCreatedAt();
                    if (started != null) node.put("startedAt", started.toString());
                    if (run.getCompletedAt() != null) node.put("completedAt", run.getCompletedAt().toString());
                    if (run.getParentSessionId() != null) node.put("parentSessionId", run.getParentSessionId());
                    appendUsageSnapshot(node, run.getUsageSnapshot());
                }
            }
        }
        return data;
    }

    private static void putIntIfNumber(ObjectNode node, String key, Object value) {
        if (value instanceof Number n) node.put(key, n.intValue());
    }

    private static void appendUsageSnapshot(ObjectNode target, String snapshotJson) {
        if (snapshotJson == null || snapshotJson.isBlank()) return;
        try {
            JsonNode snap = JsonUtils.standardMapper().readTree(snapshotJson);
            long input = snap.path("input_tokens").asLong(0);
            long output = snap.path("output_tokens").asLong(0);
            long cache = snap.path("cache_read_tokens").asLong(0) + snap.path("cache_creation_tokens").asLong(0);
            long activeMs = snap.path("active_ms").asLong(0);
            if (snap.hasNonNull("input_tokens") || snap.hasNonNull("output_tokens")) {
                target.put("inputTokens", input);
                target.put("outputTokens", output);
                target.put("totalTokens", input + output + cache);
            }
            if (activeMs > 0) target.put("activeMs", activeMs);
        } catch (IOException | RuntimeException ignored) {
        }
    }

    /**
     * {@code /timeline} and {@code /dashboard timeline}: the terminal's journal view
     * ({@link DashboardTimelineCommands}) over this chat's activity journal, which each web run
     * writes. A request holds no view, so the page cursor is saved per session and {@code next}
     * resumes it; {@code inspect:ID} looks in the recent page. Following refreshes a terminal view; the
     * web chat streams a run's activity as it happens, so typed input answers one page.
     */
    public static WebCommandResolver.Resolution timeline(String command, String arguments, String sessionId,
                                                         Path directory, ToolContext principal) {
        String args = arguments == null ? "" : arguments.strip();
        if (directory == null || principal == null || sessionId == null || sessionId.isBlank()) {
            return outcome(false, command, command + " needs this chat's workspace and agent; no timeline was read.");
        }
        if (args.equals("follow") || args.equals("stop")) {
            return outcome(false, command, "Follow keeps a view open: use Follow in the Tasks panel (Session"
                    + " configuration), which streams this chat's journal as it changes, between runs too. Typed "
                    + command + " answers one page, and " + command + " next pages older evidence.");
        }
        ActivityIdentity identity = ActivityIdentity.conversation(sessionId, directory);
        try (DashboardTimelineCommands view = new DashboardTimelineCommands(new ActivityStorage(), () -> identity,
                text -> { }, List::of, () -> principal.checkPermission("read", "Read session timeline"))) {
            String text;
            if (args.equals("next")) {
                SessionTimelineCursor saved = loadCursor(sessionId);
                if (saved == null) return timelinePage(true, command,
                        "No older journal page. Run /timeline to refresh recent evidence.", false);
                text = view.resume(saved);
            } else {
                if (args.startsWith("inspect:")) view.command(""); // inspect reads the displayed page
                text = view.command(args);
            }
            boolean ok = !text.startsWith("Timeline unavailable:");
            // A page moves the saved cursor; inspect and the token report leave it where it was.
            if (ok && !args.startsWith("inspect:") && !args.equals("tokens") && !args.startsWith("tokens ")) {
                saveCursor(sessionId, view.cursor());
            }
            return timelinePage(ok, command, text, loadCursor(sessionId) != null);
        }
    }

    /** A timeline answer; {@code data.older} tells the Tasks panel whether {@code next} has a page. */
    private static WebCommandResolver.Resolution timelinePage(boolean ok, String command, String text, boolean older) {
        ObjectNode data = JsonUtils.standardMapper().createObjectNode()
                .put("menu", "timeline")
                .put("topic", "timeline")
                .put("older", older);
        return new WebCommandResolver.Resolution(ok ? WebCommandResolver.Status.COMPLETED
                : WebCommandResolver.Status.INVALID, command, text, null, data);
    }

    private static Path cursorFile(String sessionId) {
        return KompileHome.homeDirectory().toPath().resolve("web-session-state")
                .resolve(sessionId + ".timeline-cursor.json");
    }

    /** Best effort: a cursor that cannot be saved only means {@code next} starts again from recent. */
    static void saveCursor(String sessionId, SessionTimelineCursor cursor) {
        if (!BackgroundProcessManager.isSafeSessionId(sessionId)) return;
        Path file = cursorFile(sessionId);
        try {
            if (cursor == null) { Files.deleteIfExists(file); return; }
            SessionTimelineQuery query = cursor.query();
            ActivityIdentity identity = query.identity();
            ObjectNode json = JsonUtils.standardMapper().createObjectNode()
                    .put("generation", cursor.generation()).put("snapshotSize", cursor.snapshotSize())
                    .put("beforeOffset", cursor.beforeOffset());
            ObjectNode q = json.putObject("query").put("limit", query.limit()).put("maxBytes", query.maxBytes())
                    .put("runId", query.runId()).put("kind", query.kind()).put("outcome", query.outcome())
                    .put("from", query.from() == null ? null : query.from().toString())
                    .put("to", query.to() == null ? null : query.to().toString());
            q.putObject("identity").put("source", identity.source()).put("conversationId", identity.conversationId())
                    .put("runId", identity.runId()).put("actorId", identity.actorId())
                    .put("parentActorId", identity.parentActorId()).put("projectDirectory", identity.projectDirectory());
            Files.createDirectories(file.getParent());
            Path temporary = Files.createTempFile(file.getParent(), sessionId, ".tmp");
            try {
                Files.writeString(temporary, json.toString());
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally { Files.deleteIfExists(temporary); }
        } catch (IOException | RuntimeException ignored) {
            // next falls back to the recent page; the page itself was already answered.
        }
    }

    static SessionTimelineCursor loadCursor(String sessionId) {
        if (!BackgroundProcessManager.isSafeSessionId(sessionId)) return null;
        try {
            Path file = cursorFile(sessionId);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
            JsonNode json = JsonUtils.standardMapper().readTree(Files.readString(file));
            JsonNode q = json.path("query");
            JsonNode i = q.path("identity");
            ActivityIdentity identity = new ActivityIdentity(text(i, "source"), text(i, "conversationId"),
                    text(i, "runId"), text(i, "actorId"), text(i, "parentActorId"), text(i, "projectDirectory"));
            // A cursor saved for another conversation is not this chat's next page.
            if (!sessionId.equals(identity.conversationId())) return null;
            String from = text(q, "from");
            String to = text(q, "to");
            SessionTimelineQuery query = new SessionTimelineQuery(identity, text(q, "runId"), text(q, "kind"),
                    text(q, "outcome"), from == null ? null : Instant.parse(from), to == null ? null : Instant.parse(to),
                    q.path("limit").asInt(), q.path("maxBytes").asInt());
            return new SessionTimelineCursor(query, json.path("generation").asText(),
                    json.path("snapshotSize").asLong(), json.path("beforeOffset").asLong());
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() ? value.asText() : null;
    }

    /**
     * {@code /stats}: bare is this chat's journaled usage since it began (the terminal's bare form
     * adds live process counters such as duration and turns, which a web run does not keep);
     * {@code /stats tools ...} is the terminal's insights token drill-down.
     */
    public static WebCommandResolver.Resolution stats(String arguments, String sessionId, Path directory,
                                                      ToolContext principal) {
        String command = "/stats";
        String rest = arguments == null ? "" : arguments.strip();
        if (directory == null) return outcome(false, command, command + " needs this chat's workspace; no report was read.");
        if (rest.isEmpty()) {
            StringBuilder summary = new StringBuilder("Session usage (journaled model requests; live counters such as duration"
                    + " and turn counts exist only in the terminal process):\n")
                    .append(UsageCostCommand.chatReport("session", directory, sessionId));
            String toolLine = sessionToolSummary(sessionId);
            if (!toolLine.isEmpty()) {
                summary.append('\n').append(toolLine).append('\n');
            }
            return outcome(true, command, summary.toString());
        }
        if (!rest.equals("tools") && !rest.startsWith("tools ")) {
            return outcome(false, command, "Usage: /stats [tools [tokens] [tool:NAME] [session:ID] [call:ID] [offset:N] [last 7 days]]");
        }
        if (principal == null) return outcome(false, command, command + " needs this chat's agent; no report was read.");
        try {
            ToolResult result = new InsightsTool().execute(
                    ChatCommandRouter.toolStatsArguments(JsonUtils.standardMapper(), rest.substring(5)), principal);
            return outcome(!result.isError(), command, result.getOutput());
        } catch (ToolExecutionException failure) {
            return outcome(false, command, failure.isPermissionDenied()
                    ? "Permission denied: " + failure.getMessage() : "Stats report error: " + failure.getMessage());
        }
    }

    private static Path conversations() {
        return KompileHome.homeDirectory().toPath().resolve("conversations");
    }

    /** Bounded per-session tool summary for bare web /stats (parity with CLI /stats tool breakdown). */
    private static String sessionToolSummary(String sessionId) {
        if (sessionId == null || sessionId.isBlank() || !BackgroundProcessManager.isSafeSessionId(sessionId)) {
            return "";
        }
        try {
            var config = ai.kompile.cli.insights.InsightsConfig.load();
            var source = new ai.kompile.cli.insights.ToolUsageInsights(
                    conversations().resolve("tool-calls"), config);
            var query = ai.kompile.cli.insights.InsightsQuery.builder()
                    .sessionIds(java.util.Set.of(sessionId))
                    .build();
            var line = source.panelLine(query);
            if (line == null || line.text().endsWith("no calls yet")) return "";
            StringBuilder out = new StringBuilder(line.text());
            if (line.detail() != null && !line.detail().isBlank()) {
                out.append("\n  ").append(line.detail());
            }
            return out.toString();
        } catch (IOException | RuntimeException ignored) {
            return "";
        }
    }

    /**
     * {@code /subagent-breakdown [subagent-id|latest]}: where a child's tokens came from, limited to
     * workers that ran in this chat's project (the terminal lists every project's).
     */
    public static WebCommandResolver.Resolution subagentBreakdown(String arguments, Path directory) {
        String command = "/subagent-breakdown";
        if (directory == null) return outcome(false, command, command + " needs this chat's workspace; nothing was read.");
        return outcome(true, command, SubagentBreakdown.commandForProject(arguments == null ? "" : arguments.strip(), directory));
    }

    private static WebCommandResolver.Resolution outcome(boolean ok, String command, String text) {
        return new WebCommandResolver.Resolution(ok ? WebCommandResolver.Status.COMPLETED
                : WebCommandResolver.Status.INVALID, command, text, null);
    }
}
