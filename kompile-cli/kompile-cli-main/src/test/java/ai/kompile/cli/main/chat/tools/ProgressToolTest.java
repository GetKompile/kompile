package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.SessionEnvironment;
import ai.kompile.cli.main.chat.agent.SubagentReportGate;
import ai.kompile.cli.main.chat.permission.PermissionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@ResourceLock("user.home")
class ProgressToolTest {

    @TempDir
    Path workDir;

    private final ObjectMapper om = new ObjectMapper();
    private ProgressTool tool;
    private ToolContext context;
    private String sessionId;
    private String previousHome;

    @BeforeEach
    void setUp() {
        previousHome = System.getProperty("user.home");
        System.setProperty("user.home", workDir.toString());
        tool = new ProgressTool();
        sessionId = "progress-" + UUID.randomUUID();
        AgentConfig agent = AgentConfig.builder("coder").enabledTools(Set.of("*")).build();
        context = new ToolContext(sessionId, agent, new PermissionService(), workDir, new ToolRegistry(om));
    }

    @AfterEach
    void restoreHome() {
        if (previousHome == null) {
            System.clearProperty("user.home");
        } else {
            System.setProperty("user.home", previousHome);
        }
    }

    @Test
    void readDefaultsToLatestReport() throws Exception {
        post("first findings", "explore-deep", "First");
        post("second findings", "reviewer", "Second");

        ToolResult result = tool.execute(om.createObjectNode().put("action", "read"), context);

        assertFalse(result.isError(), result.getOutput());
        assertTrue(result.getOutput().contains("#2"), result.getOutput());
        assertTrue(result.getOutput().contains("second findings"));
        assertFalse(result.getOutput().contains("first findings"), "default n=1 returns only the latest");
    }

    @Test
    void readNReturnsNewestFirst() throws Exception {
        post("one", "", "");
        post("two", "", "");
        post("three", "", "");

        String out = tool.execute(om.createObjectNode().put("action", "read").put("n", 2), context).getOutput();

        assertTrue(out.indexOf("three") < out.indexOf("two"), out);
        assertFalse(out.contains("one"), out);
    }

    @Test
    void postWithoutActionInfersPostAndRequiresSummary() throws Exception {
        ToolResult missing = tool.execute(om.createObjectNode().put("action", "post"), context);
        assertTrue(missing.isError());

        ToolResult posted = tool.execute(om.createObjectNode().put("summary", "inferred"), context);
        assertFalse(posted.isError(), posted.getOutput());
        assertTrue(posted.getOutput().contains("/progress-reports"));
        assertEquals("inferred", ProgressTool.latest(sessionId, 1).get(0).summary());
    }

    @Test
    void emptyLogAndInvalidN() throws Exception {
        assertTrue(tool.execute(om.createObjectNode(), context).getOutput().contains("No progress reports"));
        assertTrue(tool.execute(om.createObjectNode().put("action", "read").put("n", 0), context).isError());
    }

    @Test
    void logIsSessionScopedAndBounded() throws Exception {
        String other = "progress-other-" + UUID.randomUUID();
        ProgressTool.post(other, "a", "", "other session");
        for (int i = 1; i <= ProgressTool.MAX_ENTRIES + 5; i++) {
            ProgressTool.post(sessionId, "a", "", "report " + i);
        }

        List<ProgressTool.Report> all = ProgressTool.latest(sessionId, ProgressTool.MAX_ENTRIES + 10);
        assertEquals(ProgressTool.MAX_ENTRIES, all.size());
        assertEquals(ProgressTool.MAX_ENTRIES + 5, all.get(0).seq(), "seq keeps counting past trimming");
        assertEquals(List.of("other session"),
                ProgressTool.latest(other, 5).stream().map(ProgressTool.Report::summary).toList());
    }

    @Test
    void subagentPostsAreTaggedIntoTheOrchestratorLogAndFilterable() throws Exception {
        post("orchestrator note", "lead", "");
        String orchestrator = ProgressTool.reportSessionFor(context);
        ToolContext child = new ToolContext("child-session",
                AgentConfig.builder("explore").isSubagent(true).build(), new PermissionService(), workDir,
                new ToolRegistry(om));
        child.bindProgressReport(orchestrator, "run-42");

        ToolResult posted = tool.execute(om.createObjectNode().put("summary", "child findings"), child);

        assertTrue(posted.getOutput().contains("subagent run run-42"), posted.getOutput());
        ProgressTool.Report report = ProgressTool.latestSubagent(orchestrator, 5).get(0);
        assertEquals("explore", report.agent());
        assertEquals("run-42", report.runId());
        String subagents = read(om.createObjectNode().put("source", "subagent").put("n", 5));
        assertTrue(subagents.contains("child findings") && !subagents.contains("orchestrator note"), subagents);
        String agents = read(om.createObjectNode().put("source", "agent").put("n", 5));
        assertTrue(agents.contains("orchestrator note") && !agents.contains("child findings"), agents);
        assertTrue(read(om.createObjectNode().put("run_id", "run-42")).contains("child findings"));
        assertTrue(read(om.createObjectNode().put("run_id", "run-7")).contains("match that source/run_id"));
        assertTrue(ProgressTool.hasRunReport(orchestrator, "run-42"));
        assertFalse(ProgressTool.hasRunReport(orchestrator, "run-7"));
    }

    @Test
    void aProviderRunChildsOwnServerPostsAsItsRunIntoTheNamedLog() throws Exception {
        // The Kompile MCP server Claude Code starts for a native child resolves its own
        // transcript session; the launch environment names the run and the orchestrator log.
        String orchestrator = "orchestrator-" + UUID.randomUUID();
        Map<String, String> launch = new HashMap<>(ProgressTool.subagentEnvironment(orchestrator, "run-9", "researcher"));
        launch.put("KOMPILE_SUBAGENT_DEPTH", "1");
        Instant before = Instant.now();

        ToolResult posted = SessionEnvironment.call(launch,
                () -> tool.execute(om.createObjectNode().put("summary", "provider-side findings"), context));

        assertTrue(posted.getOutput().contains("subagent run run-9"), posted.getOutput());
        ProgressTool.Report report = ProgressTool.latestSubagent(orchestrator, 1).get(0);
        assertEquals("researcher", report.agent());
        assertEquals("provider-side findings", report.summary());
        assertTrue(ProgressTool.latest(sessionId, 5).isEmpty(), "nothing lands in the child server's own log");
        assertTrue(ProgressTool.hasRunReport(orchestrator, "run-9", before));
        assertFalse(ProgressTool.hasRunReport(orchestrator, "run-9", Instant.now().plusSeconds(60)),
                "a report from before this run started is not this run's");
        // Without the depth the same environment is an ordinary agent post.
        launch.remove("KOMPILE_SUBAGENT_DEPTH");
        SessionEnvironment.call(launch, () -> tool.execute(om.createObjectNode().put("summary", "top"), context));
        assertEquals(ProgressTool.SOURCE_AGENT, ProgressTool.latest(sessionId, 1).get(0).source());
    }

    @Test
    void reportPostDetectionIgnoresNamespacesAndReads() {
        ObjectNode summary = om.createObjectNode().put("summary", "s");
        assertTrue(SubagentReportGate.isReportPost("progress", summary));
        assertTrue(SubagentReportGate.isReportPost("mcp__kompile__progress", summary));
        assertTrue(SubagentReportGate.isReportPost("kompile.progress", summary));
        assertFalse(SubagentReportGate.isReportPost("progress", om.createObjectNode().put("action", "read")));
        assertFalse(SubagentReportGate.isReportPost("todowrite", summary));
    }

    private String read(ObjectNode params) throws Exception {
        return tool.execute(params.put("action", "read"), context).getOutput();
    }

    private void post(String summary, String agent, String title) throws Exception {
        ObjectNode params = om.createObjectNode().put("action", "post").put("summary", summary)
                .put("agent", agent).put("title", title);
        ToolResult result = tool.execute(params, context);
        assertFalse(result.isError(), result.getOutput());
    }
}
