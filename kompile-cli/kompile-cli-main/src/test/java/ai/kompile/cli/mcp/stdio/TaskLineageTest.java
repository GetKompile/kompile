package ai.kompile.cli.mcp.stdio;

import ai.kompile.cli.main.chat.agent.SessionEnvironment;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.ToolResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@TemporaryUserHome
class TaskLineageTest {
    @TempDir Path project;

    @BeforeEach
    void projectOwnsItsRegistry() throws Exception {
        Files.createDirectories(project.resolve(".kompile"));
    }

    private TaskRecord child(String id) {
        return TaskRecord.builder().taskId(id).taskType(TaskLineage.SUBAGENT_TYPE).agentName("claude")
                .sessionId(id).outputPath(project.resolve(id + ".log").toString()).build();
    }

    @Test
    void backgroundDelegationRecordsUnderReturnedIdAndLinksItsChildren() throws Exception {
        ToolResult result = SessionEnvironment.call(Map.of(TaskLineage.BACKGROUND_TASK_KEY, "bg-task-1-1"),
                () -> TaskLineage.track(project, "multi_task",
                        Map.of("description", "review", "subtasks", List.of(Map.of("name", "a"), Map.of("name", "b"))),
                        () -> {
                            ExecutorService pool = Executors.newFixedThreadPool(2);
                            try {
                                var first = pool.submit(TaskLineage.wrapNamed("a", () -> {
                                    TaskLineage.start(project, child("subagent-claude-a")).completed("done a");
                                    return null;
                                }));
                                var second = pool.submit(TaskLineage.wrapNamed("b", () -> {
                                    TaskLineage.start(project, child("subagent-claude-b")).failed("boom");
                                    return null;
                                }));
                                first.get();
                                second.get();
                            } finally {
                                pool.shutdownNow();
                            }
                            return ToolResult.success("batch finished");
                        }));
        assertFalse(result.isError());

        TaskRegistry registry = TaskLineage.registry(project);
        assertEquals(project.resolve(".kompile/task-registry"), registry.getRegistryDir());
        TaskRecord parent = registry.get("bg-task-1-1");
        assertEquals("multi_task", parent.getTaskType());
        assertEquals(TaskRecord.Status.COMPLETED, parent.getStatus());
        assertEquals("review", parent.getDescription());
        assertEquals("2 subtasks: a b", parent.getPromptSummary());
        assertEquals(ProcessHandle.current().pid(), parent.getOwnerPid());

        List<TaskRecord> children = registry.listChildren("bg-task-1-1");
        assertEquals(List.of("subagent-claude-a", "subagent-claude-b"),
                children.stream().map(TaskRecord::getTaskId).sorted().toList());
        TaskRecord a = registry.get("subagent-claude-a");
        assertEquals("a", a.getSubtaskName());
        assertEquals(TaskRecord.Status.COMPLETED, a.getStatus());
        TaskRecord b = registry.get("subagent-claude-b");
        assertEquals("b", b.getSubtaskName());
        assertEquals(TaskRecord.Status.FAILED, b.getStatus());
        assertEquals("boom", b.getResultSummary());
    }

    @Test
    void waitedOnDelegationGetsItsOwnIdAndChildDelegationsNestUnderTheChild() throws Exception {
        AtomicReference<String> grandchildParent = new AtomicReference<>();
        TaskLineage.track(project, "task", Map.of("prompt", "investigate"), () -> {
            TaskLineage.Handle handle = TaskLineage.start(project, child("subagent-claude-c"));
            TaskLineage.callAs(handle.taskId(), () -> {
                // A background id never leaks below the call it belongs to.
                assertNull(SessionEnvironment.get(TaskLineage.BACKGROUND_TASK_KEY));
                grandchildParent.set(TaskLineage.currentParent());
                return null;
            });
            handle.completed("ok");
            return ToolResult.success("ok");
        });
        TaskRegistry registry = TaskLineage.registry(project);
        TaskRecord child = registry.get("subagent-claude-c");
        assertTrue(child.getParentTaskId().startsWith("task-task-"), child.getParentTaskId());
        assertEquals("investigate", registry.get(child.getParentTaskId()).getPromptSummary());
        assertEquals("subagent-claude-c", grandchildParent.get());
    }

    @Test
    void onlyCallsThatLaunchSubagentsAreRecorded() throws Exception {
        assertEquals("listed", TaskLineage.track(project, "subagent_resume", Map.of("action", "list"),
                () -> ToolResult.success("listed")).getOutput());
        assertEquals("read", TaskLineage.track(project, "read", Map.of(), () -> ToolResult.success("read")).getOutput());
        assertTrue(TaskLineage.registry(project).listAll().isEmpty());
        assertTrue(TaskLineage.isDelegation("subagent_resume", Map.of("action", "resume")));
        assertTrue(TaskLineage.mayDelegate("quorum_task"));
        assertFalse(TaskLineage.mayDelegate("task_transcript"));
    }

    @Test
    void failedAndThrowingDelegationsEndTheirRecord() {
        assertThrows(IllegalStateException.class, () -> SessionEnvironment.call(
                Map.of(TaskLineage.BACKGROUND_TASK_KEY, "bg-task-2-1"),
                () -> TaskLineage.track(project, "task", Map.of(), () -> { throw new IllegalStateException("no agent"); })));
        TaskRecord thrown = TaskLineage.registry(project).get("bg-task-2-1");
        assertEquals(TaskRecord.Status.FAILED, thrown.getStatus());
        assertTrue(thrown.getResultSummary().contains("no agent"));
    }

    @Test
    void childOverlayDropsTheCallersSingleUseKeys() {
        Map<String, String> overlay = TaskLineage.childOverlay(Map.of(
                TaskLineage.BACKGROUND_TASK_KEY, "bg", TaskLineage.SUBTASK_NAME_KEY, "a",
                TaskLineage.PARENT_TASK_KEY, "old", "KOMPILE_AGENT_NAME", "claude"), "subagent-x");
        assertEquals(Map.of(TaskLineage.PARENT_TASK_KEY, "subagent-x", "KOMPILE_AGENT_NAME", "claude"), overlay);
    }

    @Test
    void backgroundSubmissionRunsUnderTheIdItReturns() throws Exception {
        AsyncToolExecutor executor = new AsyncToolExecutor(null);
        try {
            AtomicReference<String> seen = new AtomicReference<>();
            String id = executor.submit("task", () -> {
                seen.set(SessionEnvironment.get(TaskLineage.BACKGROUND_TASK_KEY));
                return ToolResult.success("ok");
            });
            executor.awaitCompletion(id, 10_000);
            assertEquals(id, seen.get());
        } finally {
            executor.shutdown();
        }
    }
}
