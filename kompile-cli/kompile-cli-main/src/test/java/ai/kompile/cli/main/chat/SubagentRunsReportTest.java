package ai.kompile.cli.main.chat;

import ai.kompile.cli.mcp.stdio.TaskLineage;
import ai.kompile.cli.mcp.stdio.TaskRecord;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SubagentRunsReportTest {
    private static final Instant NOW = Instant.parse("2026-11-20T12:00:00Z");

    private static TaskRecord run(String id, String parent, String agent, TaskRecord.Status status,
                                  Instant started, Instant completed, String usage) {
        TaskRecord record = new TaskRecord();
        record.setTaskId(id);
        record.setTaskType(TaskLineage.SUBAGENT_TYPE);
        record.setParentSessionId(parent);
        record.setAgentName(agent);
        record.setStatus(status);
        record.setStartedAt(started);
        record.setCompletedAt(completed);
        record.setUsageSnapshot(usage);
        return record;
    }

    @Test
    void listsOnlyThisChatsSubagentRunsWithTokensAndTimes() {
        TaskRecord done = run("subagent-explore-1", "chat-1", "explore", TaskRecord.Status.COMPLETED,
                NOW.minusSeconds(600), NOW.minusSeconds(475),
                "{\"input_tokens\":\"12000\",\"output_tokens\":\"800\",\"cache_read_tokens\":\"2000\","
                        + "\"cache_creation_tokens\":\"200\",\"active_ms\":\"64000\"}");
        TaskRecord running = run("subagent-claude-2", "chat-1", "claude", TaskRecord.Status.RUNNING,
                NOW.minusSeconds(30), null, null);
        TaskRecord otherChat = run("subagent-explore-9", "chat-2", "explore", TaskRecord.Status.COMPLETED,
                NOW.minusSeconds(60), NOW, "{\"input_tokens\":\"5\",\"output_tokens\":\"5\"}");
        TaskRecord wrapper = run("multi_task-1", "chat-1", "claude", TaskRecord.Status.COMPLETED,
                NOW.minusSeconds(60), NOW, null);
        wrapper.setTaskType("multi_task");

        String report = SubagentRunsReport.render(List.of(done, running, otherChat, wrapper), "chat-1", NOW);

        assertTrue(report.contains("Subagent runs · 2 runs · 15.0K tokens · model time 1m 4s"), report);
        assertTrue(report.contains("MODEL TIME"), report);
        String doneRow = line(report, "subagent-explore-1");
        assertTrue(doneRow.contains("completed") && doneRow.contains("2m 5s") && doneRow.contains("1m 4s")
                && doneRow.contains("12.0K") && doneRow.contains("800") && doneRow.contains("15.0K"), doneRow);
        // A live run's wall clock runs to now; it has reported no usage yet.
        String liveRow = line(report, "subagent-claude-2");
        assertTrue(liveRow.contains("running") && liveRow.contains("30s"), liveRow);
        assertFalse(report.contains("subagent-explore-9"), report);
        assertFalse(report.contains("multi_task-1"), report);
        // Newest first.
        assertTrue(report.indexOf("subagent-claude-2") < report.indexOf("subagent-explore-1"), report);
    }

    @Test
    void emptyWhenTheChatLaunchedNoneAndCapsLongLists() {
        assertEquals("", SubagentRunsReport.render(List.of(), "chat-1", NOW));
        assertEquals("", SubagentRunsReport.render(null, "chat-1", NOW));
        assertEquals("", SubagentRunsReport.render(List.of(run("subagent-a", "chat-2", "a",
                TaskRecord.Status.COMPLETED, NOW, NOW, null)), "chat-1", NOW));

        List<TaskRecord> many = new ArrayList<>();
        for (int i = 0; i < SubagentRunsReport.MAX_ROWS + 3; i++) {
            many.add(run("subagent-x-" + i, "chat-1", "x", TaskRecord.Status.COMPLETED,
                    NOW.minusSeconds(1000 - i), NOW.minusSeconds(900 - i), "{\"input_tokens\":\"10\",\"output_tokens\":\"0\"}"));
        }
        String report = SubagentRunsReport.render(many, "chat-1", NOW);
        assertTrue(report.contains((SubagentRunsReport.MAX_ROWS + 3) + " runs · 230 tokens"), report);
        assertTrue(report.contains("+3 older runs not listed"), report);
        assertFalse(report.contains("subagent-x-0 "), report);
    }

    @Test
    void unreadableUsageShowsDashesNotZeros() {
        String report = SubagentRunsReport.render(List.of(run("subagent-bad", "chat-1", "explore",
                TaskRecord.Status.FAILED, NOW.minusSeconds(10), NOW, "{not json")), "chat-1", NOW);
        String row = line(report, "subagent-bad");
        assertTrue(row.contains("failed") && row.contains("10s"), row);
        assertFalse(row.contains(" 0 "), row);
    }

    private static String line(String report, String id) {
        return report.lines().filter(line -> line.contains(id)).findFirst().orElse("");
    }
}
