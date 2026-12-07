package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.ChatCommandCatalog;
import ai.kompile.cli.main.chat.ChatCompleter;
import ai.kompile.cli.main.chat.ChatRepl;
import ai.kompile.cli.main.chat.activity.ActivityStorage;
import ai.kompile.cli.main.chat.activity.ConversationActivityService;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.SubagentBreakdown;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.ProgressTool;
import ai.kompile.cli.main.chat.tools.TodoWriteTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Web input answers the task, progress and subagent reports from the terminal's own owners. */
@TemporaryUserHome
class WebTaskReportsTest {
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    // The task and progress stores live under the (class-scoped) temporary home: one session per test.
    private final String session = "web-task-" + UUID.randomUUID();
    @TempDir Path project;

    @Test
    void todosAndFilteredViewsReadThisSessionsTaskList() throws Exception {
        addTask(session, "Ship the parser", "in_progress");
        addTask(session, "Write docs", "completed");
        addTask(session, "Old idea", "cancelled");
        addTask("someone-else", "Foreign task", "pending");

        String all = completed("/todos").text();
        for (String subject : new String[]{"Ship the parser", "Write docs", "Old idea"}) assertTrue(all.contains(subject), all);
        assertFalse(all.contains("Foreign task"), all);
        assertFalse(all.contains("\u001B["), "web text carries no terminal escapes: " + all);

        String ongoing = completed("/todos-ongoing").text();
        assertTrue(ongoing.contains("Ship the parser"), ongoing);
        assertFalse(ongoing.contains("Write docs"), ongoing);
        assertTrue(completed("/todos-completed").text().contains("Write docs"));
        String canceled = completed("/todos-canceled").text();
        assertTrue(canceled.contains("Old idea"), canceled);
        assertFalse(canceled.contains("Ship the parser"), canceled);
    }

    @Test
    void emptyTaskListsSayWhichViewIsEmpty() throws Exception {
        assertEquals("No tasks in the current session.", completed("/todos").text());
        addTask(session, "Done already", "completed");
        assertEquals("No ongoing tasks in the current session.", completed("/todos-ongoing").text());
        assertEquals(WebCommandResolver.Status.INVALID, resolve("/todos extra").status());
    }

    @Test
    void progressReportsReturnNewestFirstAndSubagentOnlyView() throws Exception {
        assertEquals("No progress reports in the current session.", completed("/progress-reports").text());
        ProgressTool.post(session, "lead", "first", "first report");
        ProgressTool.post(session, "lead", "second", "second report");
        ProgressTool.post("other-session", "lead", "", "not ours");

        String latest = completed("/progress-reports").text();
        assertTrue(latest.contains("second report"), latest);
        assertFalse(latest.contains("first report"), "default is the newest one: " + latest);
        String both = completed("/progress-reports 5").text();
        assertTrue(both.contains("first report") && both.contains("second report"), both);
        assertFalse(both.contains("not ours"), both);
        assertTrue(both.indexOf("second report") < both.indexOf("first report"), "newest first: " + both);
        assertEquals("No subagent progress reports in the current session.",
                completed("/progress-reports-subagents 3").text());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/progress-reports 0", "/progress-reports -2", "/progress-reports many",
            "/progress-reports-subagents x"})
    void badReportCountsAreInvalidWithUsage(String input) {
        WebCommandResolver.Resolution result = resolve(input);
        assertEquals(WebCommandResolver.Status.INVALID, result.status(), result.toString());
        assertTrue(result.text().startsWith("Usage: /progress-reports"), result.text());
    }

    @Test
    void dashboardTasksCarriesOwnerCountsAndRejectsUnsupportedSelectors() throws Exception {
        addTask(session, "Counted task", "pending");
        WebCommandResolver.Resolution resolved = completed("/dashboard-tasks");
        String report = resolved.text();
        assertTrue(report.startsWith("Scope: tasks: current transcript session"), report);
        assertTrue(report.contains("Coverage: 1 tasks; pending 1"), report);
        assertTrue(report.contains("Counted task"), report);
        assertNotNull(resolved.data());
        assertEquals("dashboard", resolved.data().path("menu").asText());
        assertEquals("tasks", resolved.data().path("topic").asText());
        assertEquals(1, resolved.data().path("counts").path("total").asInt());
        assertEquals(1, resolved.data().path("items").size());
        assertEquals("Counted task", resolved.data().path("items").get(0).path("subject").asText());
        assertEquals(WebCommandResolver.Status.INVALID, resolve("/dashboard-tasks last 2 hours").status());
    }

    @Test
    void subagentBreakdownListsOnlyThisProjectsWorkers(@TempDir Path elsewhere) {
        breakdown("subagent-mine-" + session, project);
        breakdown("subagent-theirs-" + session, elsewhere);
        SubagentBreakdown legacy = new SubagentBreakdown("subagent-legacy-" + session); // saved before projects were recorded
        legacy.describe("legacy", "anthropic|claude-code|haiku", "haiku", List.of());
        legacy.save();

        String listing = completed("/subagent-breakdown").text();
        assertTrue(listing.contains("subagent-mine-" + session), listing);
        assertFalse(listing.contains("subagent-theirs-"), listing);
        assertFalse(listing.contains("subagent-legacy-"), listing);
        assertTrue(completed("/subagent-breakdown subagent-theirs-" + session).text().startsWith("No breakdown"));
        assertTrue(completed("/subagent-breakdown subagent-mine-" + session).text().contains("mine"));
        // The terminal still lists every project's.
        assertTrue(SubagentBreakdown.command("").contains("subagent-theirs-" + session));
    }

    @Test
    void bareSubagentsListsDelegationTargetsLikeTheTerminal() {
        WebCommandResolver.Resolution result = completed("/subagents");
        assertTrue(result.text().contains("Saved durable children: /subagents saved"), result.text());
        assertEquals("types", result.data().path("action").asText());
        assertTrue(result.data().path("agents").isArray());
    }

    @Test
    void dashboardTopicsAnswerFromTheTerminalsOwners() {
        String tokens = completed("/dashboard-tokens").text();
        assertTrue(tokens.contains("Tool breakdown"), tokens);
        String collapsed = completed("/dashboard tools").text();
        assertTrue(collapsed.startsWith("Scope: tools: current session"), collapsed);
        assertTrue(completed("/dashboard").text().contains("Reports: /dashboard <topic>"));
        WebCommandResolver.Resolution control = resolve("/dashboard refresh");
        assertEquals(WebCommandResolver.Status.INVALID, control.status());
        assertTrue(control.text().contains("terminal's dashboard panel"), control.text());
        for (String timeline : new String[]{"/timeline", "/dashboard-timeline", "/dashboard timeline"}) {
            String empty = completed(timeline).text();
            assertTrue(empty.startsWith("Timeline · " + session), empty);
            assertTrue(empty.contains("No matching retained events"), empty);
        }
    }

    @Test
    void timelineReadsTheJournalAWebRunWrites() {
        // The recorder HeadlessAgentRunner opens for each web run, under the same session and project.
        ChatRepl.TimelineLifecycle run = new ChatRepl.TimelineLifecycle(
                new ConversationActivityService(new ActivityStorage(), List.of()), session, project, false);
        String turn = run.turnStarted("web-run-owner");
        run.toolStarted("call-1", "read");
        run.toolFinished("call-1", "read", false);
        run.toolDenied("call-2", "bash");
        run.turnFinished(turn);
        run.close();

        String page = completed("/timeline").text();
        for (String expected : new String[]{"run.started", "turn.started", "tool.started", "tool.finished",
                "tool.denied", "turn.finished", "run.closed", "tool=read", "tool=bash"}) {
            assertTrue(page.contains(expected), expected + " in " + page);
        }
        assertFalse(page.contains("/timeline next"), "web has no page cursor: " + page);
        assertTrue(completed("/dashboard timeline").text().contains("tool.denied"));

        java.util.regex.Matcher id = java.util.regex.Pattern.compile("tool\\.denied .* id:(\\S+)").matcher(page);
        assertTrue(id.find(), page);
        String inspected = completed("/timeline inspect:" + id.group(1)).text();
        assertTrue(inspected.contains("tool.denied") && inspected.contains("Run: "), inspected);
        assertTrue(completed("/timeline tokens").text().length() > 0);
        // The page reached the oldest event, so there is no saved cursor; follow is terminal-side.
        assertEquals("No older journal page. Run /timeline to refresh recent evidence.", completed("/timeline next").text());
        for (String live : new String[]{"/timeline follow", "/timeline stop"}) {
            assertEquals(WebCommandResolver.Status.INVALID, resolve(live).status(), live);
        }
        assertEquals(WebCommandResolver.Status.INVALID, resolve("/timeline limit:500").status());
    }

    @Test
    void statsReportsJournaledUsageAndTheToolDrillDown() {
        assertTrue(completed("/stats").text().startsWith("Session usage (journaled model requests"));
        assertEquals(WebCommandResolver.Status.COMPLETED, resolve("/stats tools").status());
        assertTrue(resolve("/stats nonsense").text().startsWith("Usage: /stats"));
    }

    @Test
    void planModePersistsPerSessionAndSurvivesOtherSelections() {
        assertEquals("Planning mode: off", completed("/plan").text());
        assertTrue(completed("/plan on").text().startsWith("Planning mode enabled"));
        ChatSessionStateStore store = new ChatSessionStateStore();
        assertTrue(store.loadPlanMode(session, project));
        store.updateRole(session, project, "reviewer");
        store.updateModel(session, project, "some-model");
        store.clearRoute(session, project);
        assertTrue(store.loadPlanMode(session, project), "other session selections keep planning mode");
        assertEquals("Planning mode: on", completed("/plan").text());
        completed("/plan disable");
        assertFalse(store.loadPlanMode(session, project));
        assertEquals(WebCommandResolver.Status.INVALID, resolve("/plan sometimes").status());
    }

    @Test
    void todosEditsGoThroughTodowriteAndReturnStructuredItems() throws Exception {
        addTask(session, "Ship the parser", "pending");
        String id = TodoWriteTool.getTodos(session, project).get(0).id;
        WebCommandResolver.Resolution done = completed("/todos done " + id);
        assertEquals("completed", TodoWriteTool.getTodos(session, project).get(0).status);
        assertEquals("todos", done.data().path("menu").asText());
        assertEquals("completed", done.data().path("items").get(0).path("status").asText());
        assertEquals(id, done.data().path("items").get(0).path("id").asText());
        completed("/todos reopen " + id);
        assertEquals("pending", TodoWriteTool.getTodos(session, project).get(0).status);
        assertEquals(WebCommandResolver.Status.INVALID, resolve("/todos finish " + id).status());
        assertEquals(WebCommandResolver.Status.INVALID, resolve("/todos done no-such-task").status());
        assertEquals(WebCommandResolver.Status.INVALID, resolve("/todos-ongoing done " + id).status());
    }

    @Test
    void capabilitiesCarryTheWebCommandCatalog() throws Exception {
        var json = MAPPER.readTree(ChatHarnessCapabilities.toJson(ChatHarnessCapabilities.inspect(project)));
        java.util.Map<String, com.fasterxml.jackson.databind.JsonNode> byName = new java.util.HashMap<>();
        json.path("commands").forEach(row -> byName.put(row.path("name").asText(), row));
        for (String supported : new String[]{"/todos", "/dashboard-tokens", "/plan", "/stats",
                "/sources", "/blob-store", "/explain", "/onboard", "/extension", "/auth"}) {
            assertEquals("SUPPORTED", byName.get(supported).path("webSupport").asText(), supported);
        }
        assertTrue(byName.get("/sources").path("subcommands").isArray()
                && byName.get("/sources").path("subcommands").size() >= 6,
                "Expected /sources subcommands in capabilities catalog");
        assertTrue(byName.get("/blob-store").path("subcommands").isArray()
                && byName.get("/blob-store").path("subcommands").size() >= 4,
                "Expected /blob-store subcommands in capabilities catalog");
        assertTrue(byName.get("/explain").path("subcommands").isArray()
                && byName.get("/explain").path("subcommands").size() >= 10,
                "Expected /explain subcommands in capabilities catalog");
        assertTrue(byName.get("/auth").path("subcommands").isArray()
                && byName.get("/auth").path("subcommands").size() >= 6,
                "Expected /auth subcommands in capabilities catalog");
        assertTrue(byName.get("/thinking").path("subcommands").isArray()
                && byName.get("/thinking").path("subcommands").size() >= 5,
                "Expected /thinking subcommands in capabilities catalog");
        assertFalse(byName.get("/thinking").path("description").asText().isBlank(),
                "Expected /thinking description in capabilities catalog");
        assertTrue(byName.get("/process-monitors").path("subcommands").isArray()
                && byName.get("/process-monitors").path("subcommands").size() >= 2,
                "Expected /process-monitors subcommands in capabilities catalog");
        assertTrue(byName.get("/processes").path("live").asBoolean());
        assertFalse(byName.get("/todos").path("live").asBoolean());
        assertEquals("SUPPORTED", byName.get("/timeline").path("webSupport").asText());
        assertEquals("TERMINAL_REQUIRED", byName.get("/quit").path("webSupport").asText());
        assertEquals("Show todo list; /todos done|cancel|reopen|start <id> changes a task",
                byName.get("/todos").path("description").asText());
    }

    @Test
    void newHarnessCommandsResolveCleanlyOnWeb() {
        WebCommandResolver.Resolution authBare = resolve("/auth");
        assertEquals(WebCommandResolver.Status.COMPLETED, authBare.status(), authBare.toString());
        assertEquals("auth", authBare.data().path("menu").asText());

        WebCommandResolver.Resolution authProvider = resolve("/auth claude-code");
        assertEquals(WebCommandResolver.Status.COMPLETED, authProvider.status(), authProvider.toString());
        assertEquals("auth", authProvider.data().path("menu").asText());
        assertEquals("claude-code", authProvider.data().path("provider").asText());

        WebCommandResolver.Resolution explain = completed("/explain");
        assertTrue(explain.text() != null && !explain.text().isBlank());

        WebCommandResolver.Resolution onboard = completed("/onboard");
        assertTrue(onboard.text() != null && !onboard.text().isBlank());

        WebCommandResolver.Resolution ext = completed("/extension list");
        assertTrue(ext.text() != null && !ext.text().isBlank());
    }

    private static void breakdown(String id, Path directory) {
        SubagentBreakdown b = new SubagentBreakdown(id);
        b.describe(id.contains("mine") ? "mine" : "theirs", "anthropic|claude-code|haiku", "haiku", List.of());
        b.workingDirectory(directory);
        b.save();
    }

    /** Completed for the managed passthrough/enforcer REPLs (EmulatedPassthroughCommand, EnforcerCommand), not ChatCommandRouter. */
    private static final Set<String> MANAGED_REPL_ONLY = Set.of("/rules", "/archive", "/rollback", "/diff", "/purge",
            "/keys", "/render");

    @Test
    void everyTerminalCommandIsCatalogedSoWebNeverMistakesItForASkill() {
        for (String command : ChatCompleter.commandNames()) {
            if (MANAGED_REPL_ONLY.contains(command)) continue;
            assertTrue(ChatCommandCatalog.isBuiltin(command.substring(1)), command + " is missing from ChatCommandCatalog");
        }
        // The builtin shadows a same-named project skill in the terminal; web input must match.
        assertEquals(ChatCommandCatalog.WebSupport.TERMINAL_REQUIRED, ChatCommandCatalog.webSupport("workflow"));
        assertEquals(WebCommandResolver.Status.TERMINAL_REQUIRED, resolve("/workflow").status());
        for (String report : new String[]{"todos", "todos-ongoing", "todos-completed", "todos-canceled",
                "progress-reports", "progress-reports-subagents", "dashboard-tasks", "subagent-breakdown",
                "dashboard", "dashboard-tokens", "dashboard-processes", "dashboard-timeline", "timeline",
                "stats", "plan"}) {
            assertEquals(ChatCommandCatalog.WebSupport.SUPPORTED, ChatCommandCatalog.webSupport(report), report);
        }
    }

    private WebCommandResolver.Resolution completed(String input) {
        WebCommandResolver.Resolution result = resolve(input);
        assertEquals(WebCommandResolver.Status.COMPLETED, result.status(), result.toString());
        return result;
    }

    private WebCommandResolver.Resolution resolve(String rawInput) {
        String json = MAPPER.createObjectNode().put("version", 1).put("sessionId", session)
                .put("rawInput", rawInput).toString();
        return WebCommandResolver.resolve(WebChatInput.parse(json), project);
    }

    private void addTask(String sessionId, String subject, String status) throws Exception {
        ToolContext context = new ToolContext(sessionId, AgentConfig.builder("coder").build(),
                new PermissionService(), project, new ToolRegistry(MAPPER));
        context.setAutoApproveAll(true);
        new TodoWriteTool().execute(MAPPER.createObjectNode().put("action", "add").put("subject", subject)
                .put("status", status), context);
    }
}
