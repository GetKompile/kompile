package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.SessionEnvironment;
import ai.kompile.cli.main.chat.agent.SubagentResumeMetadata;
import ai.kompile.cli.main.chat.agent.SubagentResumeService;
import ai.kompile.cli.main.chat.agent.SubagentRunner;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.SubagentTranscript;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.mcp.stdio.TaskLineage;
import ai.kompile.cli.mcp.stdio.TaskRecord;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

@TemporaryUserHome
class TaskTranscriptToolTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    @TempDir Path project;
    @TempDir Path conversations;
    private TaskTranscriptTool tool;

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(project.resolve(".kompile/process-output/session"));
        tool = new TaskTranscriptTool(MAPPER, new SubagentResumeService(conversations, MAPPER), conversations);
    }

    private ToolContext context() {
        PermissionService permissions = new PermissionService();
        permissions.allowAll();
        return new ToolContext("caller", AgentConfig.builder("caller").build(), permissions, project, new ToolRegistry(MAPPER));
    }

    private ObjectNode params() {
        return MAPPER.createObjectNode();
    }

    private Path log(String name, String... lines) throws Exception {
        Path file = project.resolve(".kompile/process-output/session/" + name + ".log");
        Files.writeString(file, String.join("\n", lines) + "\n");
        return file;
    }

    /** A running background multi_task with two named subagents, one finished, one live. */
    private void seedBatch() throws Exception {
        Path first = log("proc-001", "User:", "review module a", "found nothing");
        Path second = log("proc-002", "User:", "review module b", "reading Foo.java", "still going");
        SessionEnvironment.call(Map.of(TaskLineage.BACKGROUND_TASK_KEY, "bg-multi_task-1-1"), () -> {
            TaskLineage.start(project, TaskRecord.builder().taskId("bg-multi_task-1-1").taskType("multi_task")
                    .description("review modules").build());
            return TaskLineage.callAs("bg-multi_task-1-1", () -> {
                SessionEnvironment.call(Map.of(TaskLineage.SUBTASK_NAME_KEY, "a",
                        TaskLineage.PARENT_TASK_KEY, "bg-multi_task-1-1"), () ->
                        TaskLineage.start(project, TaskRecord.builder().taskId("subagent-claude-aaaa")
                                .taskType(TaskLineage.SUBAGENT_TYPE).agentName("claude").sessionId("subagent-claude-aaaa")
                                .outputPath(first.toString()).build())).completed("nothing found");
                SessionEnvironment.call(Map.of(TaskLineage.SUBTASK_NAME_KEY, "b",
                        TaskLineage.PARENT_TASK_KEY, "bg-multi_task-1-1"), () ->
                        TaskLineage.start(project, TaskRecord.builder().taskId("subagent-codex-bbbb")
                                .taskType(TaskLineage.SUBAGENT_TYPE).agentName("codex").sessionId("subagent-codex-bbbb")
                                .outputPath(second.toString()).build()));
                return null;
            });
        });
    }

    @Test
    void listsTasksAsATreeAndFiltersToActive() throws Exception {
        seedBatch();
        ToolResult listed = tool.execute(params(), context());
        assertFalse(listed.isError(), listed.getOutput());
        String out = listed.getOutput();
        assertTrue(out.contains("- bg-multi_task-1-1 [RUNNING] multi_task"), out);
        assertTrue(out.contains("  - subagent-claude-aaaa [COMPLETED] subagent agent=claude subtask=a"), out);
        assertTrue(out.contains("  - subagent-codex-bbbb [RUNNING] subagent agent=codex subtask=b"), out);

        ToolResult active = tool.execute(params().put("status", "active"), context());
        assertTrue(active.getOutput().contains("bg-multi_task-1-1"), active.getOutput());
    }

    @Test
    void theIdABackgroundLaunchReturnedShowsEverySubagentsLiveOutput() throws Exception {
        seedBatch();
        ToolResult shown = tool.execute(params().put("id", "bg-multi_task-1-1"), context());
        assertFalse(shown.isError(), shown.getOutput());
        String out = shown.getOutput();
        assertTrue(out.contains("subagents (2):"), out);
        assertTrue(out.contains("found nothing"), out);
        assertTrue(out.contains("still going"), out);
        assertTrue(out.contains("result: nothing found"), out);
        assertEquals(Set.of("subagent-claude-aaaa", "subagent-codex-bbbb"),
                Set.copyOf((List<?>) shown.getMetadata().get("children")));
    }

    @Test
    void aSubagentIsFoundByItsSessionIdOrItsProcessLog() throws Exception {
        seedBatch();
        ToolResult bySession = tool.execute(params().put("id", "subagent-codex-bbbb"), context());
        assertTrue(bySession.getOutput().contains("parent: bg-multi_task-1-1"), bySession.getOutput());
        assertTrue(bySession.getOutput().contains("reading Foo.java"), bySession.getOutput());

        ToolResult byProcess = tool.execute(params().put("id", "proc-002"), context());
        assertEquals("subagent-codex-bbbb", byProcess.getMetadata().get("taskId"));
    }

    @Test
    void aSavedNameResolvesToItsRecord() throws Exception {
        seedBatch();
        new SubagentResumeService(conversations, MAPPER).writeMetadata(
                SubagentResumeMetadata.create("subagent-claude-aaaa", "reviewer", "claude", "caller", null, "sonnet"));
        ToolResult byName = tool.execute(params().put("id", "reviewer"), context());
        assertEquals("subagent-claude-aaaa", byName.getMetadata().get("taskId"), byName.getOutput());
    }

    @Test
    void aRunWithoutARecordStillShowsItsTranscript() throws Exception {
        Files.writeString(conversations.resolve("subagent-claude-old1.txt"), "> old prompt\nold answer\n");
        ToolResult shown = tool.execute(params().put("id", "subagent-claude-old1"), context());
        assertFalse(shown.isError(), shown.getOutput());
        assertTrue(shown.getOutput().contains("transcript only"));
        assertTrue(shown.getOutput().contains("old answer"));

        assertTrue(tool.execute(params().put("id", "nope"), context()).isError());
    }

    @Test
    void anInProcessChildShowsItsLiveTranscript() throws Exception {
        TaskLineage.start(project, TaskRecord.builder().taskId("general-1234").taskType(TaskLineage.SUBAGENT_TYPE)
                .agentName("general").sessionId("general-1234").build());
        SubagentTranscript transcript = new SubagentTranscript();
        transcript.text("assistant", "Looking at the registry");
        transcript.toolStart("t1", "grep", "{\"pattern\":\"TaskRecord\"}");
        ToolContext context = context();
        context.getToolRegistry().setSubagentRunner(new SubagentRunner() {
            public String runSubagent(AgentConfig agent, String prompt, ToolContext parent) { throw new AssertionError(); }
            @Override public SubagentTranscript transcriptOf(String id) { return "general-1234".equals(id) ? transcript : null; }
        });
        String out = tool.execute(params().put("id", "general-1234"), context).getOutput();
        assertTrue(out.contains("Looking at the registry"), out);
        assertTrue(out.contains("[tool grep running]"), out);
    }

    @Test
    void aTailOfStreamedFragmentsIsExtendedUntilItCarriesText() {
        List<String> fragments = new ArrayList<>();
        IntStream.range(0, 500).forEach(i -> fragments.add("  w" + i));
        List<String> kept = TaskTranscriptTool.select(fragments, 10);
        assertTrue(kept.size() > 10 && kept.size() <= 100, "kept " + kept.size());
        assertEquals("  w499", kept.get(kept.size() - 1));

        List<String> prose = new ArrayList<>();
        IntStream.range(0, 50).forEach(i -> prose.add("x".repeat(120)));
        assertEquals(10, TaskTranscriptTool.select(prose, 10).size());
    }

    @Test
    void isARegisteredReadOnlyDelegationGroupTool() {
        assertEquals("task_transcript", tool.id());
        assertEquals("read", tool.permissionKey());
        assertEquals(McpToolAnnotations.READ_ONLY, tool.mcpAnnotations());
        var discovery = new DynamicToolManager();
        discovery.register(tool.id(), tool.description(), tool.parameterSchema());
        discovery.setDynamicMode(true);
        assertTrue(discovery.activateGroup("delegation").contains(tool.id()));
    }
}
