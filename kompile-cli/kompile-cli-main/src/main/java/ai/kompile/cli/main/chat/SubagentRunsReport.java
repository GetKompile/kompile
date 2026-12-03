package ai.kompile.cli.main.chat;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.mcp.stdio.TaskLineage;
import ai.kompile.cli.mcp.stdio.TaskRecord;
import ai.kompile.utils.FormatUtils;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;

/**
 * The subagent runs a chat launched, from the project's task registry: who ran, how it ended,
 * how long it ran (wall clock and model-turn time) and the tokens it spent. Shown under
 * {@code /dashboard-tasks}, whose todo list never held subagent work.
 */
public final class SubagentRunsReport {
    static final int MAX_ROWS = 20;

    private SubagentRunsReport() {
    }

    /** The section for {@code parentSessionId}'s subagent runs; empty when it launched none. */
    public static String render(List<TaskRecord> records, String parentSessionId, Instant now) {
        if (records == null || parentSessionId == null || parentSessionId.isBlank()) return "";
        List<TaskRecord> runs = records.stream()
                .filter(record -> TaskLineage.SUBAGENT_TYPE.equals(record.getTaskType()))
                .filter(record -> parentSessionId.equals(record.getParentSessionId()))
                .sorted(Comparator.comparing(SubagentRunsReport::started,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
        if (runs.isEmpty()) return "";
        long tokens = 0;
        long modelMillis = 0;
        StringBuilder rows = new StringBuilder();
        int shown = 0;
        for (TaskRecord run : runs) {
            Usage usage = Usage.of(run.getUsageSnapshot());
            tokens += usage.total();
            modelMillis += usage.activeMillis();
            if (shown++ >= MAX_ROWS) continue;
            rows.append(String.format("  %-28s %-14s %-10s %9s %10s %9s %9s %9s%n",
                    clip(run.getTaskId(), 28), clip(run.getAgentName(), 14),
                    run.getStatus() == null ? "-" : run.getStatus().name().toLowerCase(),
                    ran(run, now), usage.activeMillis() > 0 ? FormatUtils.formatDuration(usage.activeMillis()) : "-",
                    usage.known() ? FormatUtils.formatCompactNumber(usage.input()) : "-",
                    usage.known() ? FormatUtils.formatCompactNumber(usage.output()) : "-",
                    usage.known() ? FormatUtils.formatCompactNumber(usage.total()) : "-"));
        }
        StringBuilder text = new StringBuilder("\nSubagent runs · ").append(runs.size())
                .append(runs.size() == 1 ? " run" : " runs")
                .append(" · ").append(FormatUtils.formatCompactNumber(tokens)).append(" tokens");
        if (modelMillis > 0) text.append(" · model time ").append(FormatUtils.formatDuration(modelMillis));
        text.append('\n')
                .append(String.format("  %-28s %-14s %-10s %9s %10s %9s %9s %9s%n",
                        "RUN", "AGENT", "STATUS", "RAN", "MODEL TIME", "INPUT", "OUTPUT", "TOTAL"))
                .append(rows);
        if (runs.size() > MAX_ROWS) {
            text.append("  +").append(runs.size() - MAX_ROWS).append(" older runs not listed\n");
        }
        text.append("  Tokens are each run's last usage report; \"-\" means it reported none."
                + " /dashboard-tokens has the per-request journal.\n");
        return text.toString();
    }

    private static Instant started(TaskRecord record) {
        return record.getStartedAt() != null ? record.getStartedAt() : record.getCreatedAt();
    }

    /** Wall clock from start to end, or to now while it runs. */
    private static String ran(TaskRecord run, Instant now) {
        Instant start = started(run);
        if (start == null) return "-";
        Instant end = run.getCompletedAt() != null ? run.getCompletedAt() : run.isTerminal() ? null : now;
        if (end == null || end.isBefore(start)) return "-";
        return FormatUtils.formatDuration(Duration.between(start, end));
    }

    private static String clip(String value, int width) {
        if (value == null || value.isBlank()) return "-";
        String clean = value.replaceAll("\\p{Cntrl}", " ").strip();
        return clean.length() <= width ? clean : clean.substring(0, width - 1) + "…";
    }

    /** A run's usage snapshot: string-valued counters as the runners persist them. */
    record Usage(boolean known, long input, long output, long cache, long activeMillis) {
        long total() {
            return input + output + cache;
        }

        static Usage of(String json) {
            if (json == null || json.isBlank()) return new Usage(false, 0, 0, 0, 0);
            try {
                JsonNode node = JsonUtils.standardMapper().readTree(json);
                boolean known = node.hasNonNull("input_tokens") || node.hasNonNull("output_tokens");
                return new Usage(known, count(node, "input_tokens"), count(node, "output_tokens"),
                        count(node, "cache_read_tokens") + count(node, "cache_creation_tokens"),
                        count(node, "active_ms"));
            } catch (Exception unreadable) {
                return new Usage(false, 0, 0, 0, 0);
            }
        }

        private static long count(JsonNode node, String key) {
            JsonNode value = node.get(key);
            if (value == null || value.isNull()) return 0;
            try {
                return Math.max(0, value.isNumber() ? value.asLong() : Long.parseLong(value.asText().strip()));
            } catch (NumberFormatException notACount) {
                return 0;
            }
        }
    }
}
