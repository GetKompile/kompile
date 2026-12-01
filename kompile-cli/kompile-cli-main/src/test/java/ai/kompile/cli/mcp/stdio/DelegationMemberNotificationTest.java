package ai.kompile.cli.mcp.stdio;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.SessionEnvironment;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A backgrounded multi_task/quorum_task announces each member as it ends. The slow member
 * is held until the fast member's announcement arrives, so these pass only when the
 * announcement is made while the batch is still running.
 */
class DelegationMemberNotificationTest {

    private static final String BATCH_ID = "bg-multi_task-1-1";

    private final ObjectMapper objectMapper = JsonUtils.standardMapper();

    @TempDir
    Path tempDir;

    @Test
    void backgroundMultiTaskAnnouncesEachSubtaskBeforeTheBatchEnds() throws Exception {
        Recorder recorder = new Recorder("fast");
        GatedRunner runner = new GatedRunner(tempDir, agent -> "Subtask: slow".equals(agent.getDescription()),
                recorder.fastFinished);
        StdioMultiTaskTool multiTask = new StdioMultiTaskTool(null, runner, objectMapper, tempDir, null);
        multiTask.setMemberListener(recorder);

        ToolResult result = SessionEnvironment.call(Map.of(TaskLineage.BACKGROUND_TASK_KEY, BATCH_ID),
                () -> multiTask.execute(Map.of("description", "staggered",
                        "subtasks", List.of(subtask("fast"), subtask("slow")))));

        assertFalse(result.isError(), result.getOutput());
        assertTrue(runner.gateOpened, "the slow subtask ran past its gate only after 'fast' was announced");
        assertEquals(List.of("started:fast", "started:slow", "finished:fast:true", "finished:slow:true"),
                recorder.events);
    }

    /**
     * The parent's held wait on a backgrounded multi_task returns the fast subtask's result while
     * the slow one is still blocked — it is released only after that wait returned.
     */
    @Test
    @Timeout(60)
    void heldWaitOnABackgroundMultiTaskWakesForTheFastSubtaskWhileTheSlowOneRuns() throws Exception {
        AsyncToolExecutor executor = new AsyncToolExecutor(null);
        CountDownLatch release = new CountDownLatch(1);
        GatedRunner runner = new GatedRunner(tempDir, agent -> "Subtask: slow".equals(agent.getDescription()), release);
        StdioMultiTaskTool multiTask = new StdioMultiTaskTool(null, runner, objectMapper, tempDir, null);
        multiTask.setMemberListener(new DelegationMemberListener() {
            @Override
            public void memberStarted(String batchTaskId, String tool, String member) {
                executor.memberStarted(batchTaskId, member);
            }

            @Override
            public void memberFinished(String batchTaskId, String tool, String member, boolean success, String output) {
                executor.memberFinished(batchTaskId, member, success, null, output);
            }

            @Override
            public void memberCancelled(String batchTaskId, String tool, String member) {
            }
        });
        try {
            String id = executor.submit("multi_task", () -> multiTask.execute(Map.of("description", "staggered",
                    "subtasks", List.of(subtask("fast"), subtask("slow")))));

            AsyncToolExecutor.MonitorUpdate first = executor.awaitCompletionOrMember(id, 20_000);
            assertEquals("running", first.status().status(), "'slow' is still held, so the batch must be running");
            assertEquals(1, first.members().size());
            assertEquals("fast", first.members().get(0).member());
            assertTrue(first.members().get(0).success());
            assertEquals(List.of("slow"), first.running());

            release.countDown();
            AsyncToolExecutor.MonitorUpdate last;
            do {
                last = executor.awaitCompletionOrMember(id, 20_000);
            } while ("running".equals(last.status().status()));
            assertEquals("completed", last.status().status());
            assertFalse(last.status().result().isError(), last.status().result().getOutput());
            assertTrue(runner.gateOpened, "the slow subtask ran past its gate only after 'fast' reached the wait");
        } finally {
            release.countDown();
            executor.shutdown();
        }
    }

    @Test
    void synchronousMultiTaskAnnouncesNothing() throws Exception {
        Recorder recorder = new Recorder("fast");
        GatedRunner runner = new GatedRunner(tempDir, agent -> false, recorder.fastFinished);
        StdioMultiTaskTool multiTask = new StdioMultiTaskTool(null, runner, objectMapper, tempDir, null);
        multiTask.setMemberListener(recorder);

        ToolResult result = multiTask.execute(Map.of("description", "sync",
                "subtasks", List.of(subtask("fast"), subtask("slow"))));

        assertFalse(result.isError(), result.getOutput());
        assertTrue(recorder.events.isEmpty(), recorder.events.toString());
    }

    @Test
    void backgroundQuorumAnnouncesEachVoterAsItAnswers() throws Exception {
        Recorder recorder = new Recorder("codex");
        GatedRunner runner = new GatedRunner(tempDir, agent -> "claude".equals(agent.getName()),
                recorder.fastFinished);
        StdioQuorumTaskTool quorum = new StdioQuorumTaskTool(null, runner, objectMapper, tempDir);
        quorum.setMemberListener(recorder);

        ToolResult result = SessionEnvironment.call(Map.of(TaskLineage.BACKGROUND_TASK_KEY, "bg-quorum_task-1-1"),
                () -> quorum.execute(Map.of("description", "staggered vote", "prompt", "vote",
                        "agents", List.of("claude", "codex"))));

        assertFalse(result.isError(), result.getOutput());
        assertTrue(runner.gateOpened, "the slow voter answered only after 'codex' was announced");
        assertEquals(List.of("started:claude", "started:codex", "finished:codex:true", "finished:claude:true"),
                recorder.events);
    }

    private static Map<String, Object> subtask(String name) {
        Map<String, Object> subtask = new LinkedHashMap<>();
        subtask.put("name", name);
        subtask.put("prompt", "do work");
        subtask.put("agent", "codex");
        return subtask;
    }

    private static final class Recorder implements DelegationMemberListener {
        final List<String> events = new CopyOnWriteArrayList<>();
        final CountDownLatch fastFinished = new CountDownLatch(1);
        private final String fastMember;

        Recorder(String fastMember) {
            this.fastMember = fastMember;
        }

        @Override
        public void memberStarted(String batchTaskId, String tool, String member) {
            events.add("started:" + member);
        }

        @Override
        public void memberFinished(String batchTaskId, String tool, String member, boolean success, String output) {
            events.add("finished:" + member + ":" + success);
            if (fastMember.equals(member)) fastFinished.countDown();
        }

        @Override
        public void memberCancelled(String batchTaskId, String tool, String member) {
            events.add("cancelled:" + member);
        }
    }

    /** Holds the members {@code gated} selects until the fast member has been announced. */
    private static final class GatedRunner extends DirectSubagentRunnerStdio {
        private final Predicate<AgentConfig> gated;
        private final CountDownLatch gate;
        volatile boolean gateOpened;

        GatedRunner(Path workDir, Predicate<AgentConfig> gated, CountDownLatch gate) {
            super(workDir);
            this.gated = gated;
            this.gate = gate;
        }

        @Override
        DirectSubagentRunnerStdio forkForSubagent() {
            return this;
        }

        @Override
        public String runSubagent(AgentConfig agent, String prompt) {
            if (gated.test(agent)) {
                try {
                    gateOpened = gate.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return "completed";
        }
    }
}
