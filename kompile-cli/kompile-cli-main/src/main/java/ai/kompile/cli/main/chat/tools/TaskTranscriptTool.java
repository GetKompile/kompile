/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.chat.agent.SubagentBreakdown;
import ai.kompile.cli.main.chat.agent.SubagentResumeService;
import ai.kompile.cli.main.chat.agent.SubagentRunner;
import ai.kompile.cli.main.chat.render.SubagentTranscript;
import ai.kompile.cli.mcp.stdio.TaskLineage;
import ai.kompile.cli.mcp.stdio.TaskRecord;
import ai.kompile.cli.mcp.stdio.TaskRegistry;
import ai.kompile.utils.FormatUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What a delegated task is doing. Resolves whatever id a caller holds (the {@code bg-task-…} id a
 * background {@code task}/{@code multi_task}/{@code quorum_task}/{@code subagent_resume} call
 * returned, a subagent session id, a saved subagent name, a process id) through the project's
 * {@link TaskRegistry} to the subagents doing the work, and shows each one's live output while it
 * runs and after it ends. Without an id it lists recent tasks as a parent/child tree.
 *
 * <p>Read-only: it launches, stops and changes nothing.</p>
 */
public final class TaskTranscriptTool implements CliTool {

    private static final int DEFAULT_TAIL = 40;
    private static final int MAX_TAIL = 400;
    private static final int MIN_CHILD_TAIL = 8;
    private static final int MAX_DEPTH = 4;
    /** A tail of short fragments is extended until it carries about this much text per line. */
    private static final int MIN_CHARS_PER_LINE = 60;
    /** ...but never past this many physical lines per requested line. */
    private static final int MAX_FRAGMENT_FACTOR = 10;

    private final ObjectMapper mapper;
    private final SubagentResumeService resumeService;
    private final Path conversationsDir;

    public TaskTranscriptTool(ObjectMapper mapper) {
        this(mapper, new SubagentResumeService(mapper),
                KompileHome.homeDirectory().toPath().resolve("conversations"));
    }

    /** Test-visible constructor. */
    public TaskTranscriptTool(ObjectMapper mapper, SubagentResumeService resumeService, Path conversationsDir) {
        this.mapper = mapper;
        this.resumeService = resumeService;
        this.conversationsDir = conversationsDir;
    }

    @Override public String id() { return "task_transcript"; }
    @Override public String permissionKey() { return "read"; }
    @Override public McpToolAnnotations mcpAnnotations() { return McpToolAnnotations.READ_ONLY; }

    @Override public String compactHint() {
        return "What a task/multi_task/quorum_task subagent is doing: id=<bg-task id | subagent session | name | proc id> shows status + live transcript tail of it and its children; no id lists recent tasks.";
    }

    @Override public String description() {
        return "Look up what a delegated subagent is doing or did. Pass id = the Task ID a task, multi_task, "
                + "quorum_task or subagent_resume call returned (bg-task-…), a subagent session id "
                + "(subagent-…, kompile-task-…), a saved subagent name, or a process id (proc-NNN); it shows the "
                + "task's status, parent, and the live output tail of every subagent under it (each multi_task "
                + "subtask, each quorum voter), while they run and after. Omit id to list recent tasks as a tree "
                + "(status=active for running ones only). Read-only; works across sessions in this project.";
    }

    @Override public JsonNode parameterSchema() {
        ObjectNode schema = mapper.createObjectNode().put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("id").put("type", "string").put("description",
                "Task ID (bg-task-…), subagent session id, saved name, or proc id. Omit to list.");
        props.putObject("tail").put("type", "integer").put("minimum", 1).put("maximum", MAX_TAIL)
                .put("default", DEFAULT_TAIL).put("description", "Output lines to show per subagent.");
        props.putObject("status").put("type", "string").put("default", "all")
                .put("description", "List filter: active (running only) or all.")
                .putArray("enum").add("all").add("active");
        props.putObject("limit").put("type", "integer").put("minimum", 1).put("maximum", 100)
                .put("default", 20).put("description", "Top-level tasks to list.");
        props.putObject("action").put("type", "string").put("default", "transcript")
                .put("description", "transcript (default) or breakdown: where the subagent's tokens came from "
                        + "(startup sections and sources, provider overhead, requests, skill/tool loads, tool results).")
                .putArray("enum").add("transcript").add("breakdown");
        return schema;
    }

    @Override public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        for (String key : new String[]{"id", "status", "action"}) {
            if (params.hasNonNull(key) && !params.get(key).isTextual()) return ToolResult.error(key + " must be a string");
        }
        for (String key : new String[]{"tail", "limit"}) {
            if (params.hasNonNull(key) && !params.get(key).isIntegralNumber()) return ToolResult.error(key + " must be an integer");
        }
        int tail = params.path("tail").asInt(DEFAULT_TAIL);
        if (tail < 1 || tail > MAX_TAIL) return ToolResult.error("tail must be between 1 and " + MAX_TAIL);
        int limit = params.path("limit").asInt(20);
        if (limit < 1 || limit > 100) return ToolResult.error("limit must be between 1 and 100");
        String status = params.path("status").asText("all");
        if (!Set.of("all", "active").contains(status)) return ToolResult.error("status must be all or active");
        context.checkPermission(permissionKey(), "Read subagent task transcripts");

        Path workDir = context.getWorkingDirectory();
        TaskRegistry registry = TaskLineage.registry(workDir);
        registry.reconcileAll();
        registry.evictStale();
        List<TaskRecord> records = registry.listAll();
        String id = params.path("id").asText("").trim();
        String action = params.path("action").asText("transcript");
        if ("breakdown".equals(action)) return breakdown(id, records);
        if (!"transcript".equals(action)) return ToolResult.error("action must be transcript or breakdown");
        return id.isEmpty()
                ? list(records, "active".equals(status), limit)
                : show(id, records, tail, context);
    }

    // ── breakdown ────────────────────────────────────────────────────────

    /**
     * The token breakdown of a subagent: by its own id, or by the task id a dispatch returned
     * (its subagent records' ids are tried, each multi_task subtask included).
     */
    private ToolResult breakdown(String id, List<TaskRecord> records) {
        if (id.isEmpty()) return ToolResult.success("breakdowns", SubagentBreakdown.command(""));
        List<String> candidates = new ArrayList<>();
        candidates.add(id);
        for (TaskRecord record : records) {
            boolean mine = id.equals(record.getTaskId()) || id.equals(record.getParentTaskId())
                    || id.equals(record.getSessionId());
            if (!mine) continue;
            if (record.getSessionId() != null) candidates.add(record.getSessionId());
            if (record.getTaskId() != null) candidates.add(record.getTaskId());
        }
        StringBuilder out = new StringBuilder();
        Set<String> shown = new LinkedHashSet<>();
        for (String candidate : candidates) {
            if (!Files.isRegularFile(SubagentBreakdown.fileFor(candidate)) || !shown.add(candidate)) continue;
            if (out.length() > 0) out.append("\n\n");
            out.append(SubagentBreakdown.command(candidate));
        }
        return out.length() == 0
                ? ToolResult.success("breakdown", SubagentBreakdown.command(id))
                : ToolResult.success("breakdown", out.toString());
    }

    // ── list ─────────────────────────────────────────────────────────────

    private ToolResult list(List<TaskRecord> records, boolean activeOnly, int limit) {
        Map<String, TaskRecord> byId = index(records);
        List<TaskRecord> roots = records.stream()
                .filter(r -> r.getParentTaskId() == null || !byId.containsKey(r.getParentTaskId()))
                .filter(r -> !activeOnly || hasActive(r, records, 0))
                .toList();
        if (roots.isEmpty()) {
            return ToolResult.success("tasks", activeOnly
                    ? "No running tasks. task_transcript with status=all lists finished ones."
                    : "No recorded tasks in this project.", Map.of("total", 0));
        }
        StringBuilder out = new StringBuilder("Tasks, newest first (")
                .append(Math.min(limit, roots.size())).append(" of ").append(roots.size())
                .append("). Inspect one with task_transcript id=<id>.\n");
        for (TaskRecord root : roots.subList(0, Math.min(limit, roots.size()))) {
            appendTree(out, root, records, 0);
        }
        return ToolResult.success("tasks", out.toString().stripTrailing(),
                Map.of("total", roots.size(), "active", records.stream().filter(TaskRecord::isActive).count()));
    }

    private void appendTree(StringBuilder out, TaskRecord record, List<TaskRecord> records, int depth) {
        out.append("  ".repeat(depth)).append("- ").append(line(record)).append('\n');
        if (depth >= MAX_DEPTH) return;
        for (TaskRecord child : children(record, records)) appendTree(out, child, records, depth + 1);
    }

    private boolean hasActive(TaskRecord record, List<TaskRecord> records, int depth) {
        if (record.isActive()) return true;
        if (depth >= MAX_DEPTH) return false;
        return children(record, records).stream().anyMatch(child -> hasActive(child, records, depth + 1));
    }

    // ── show ─────────────────────────────────────────────────────────────

    private ToolResult show(String id, List<TaskRecord> records, int tail, ToolContext context) {
        TaskRecord record = resolve(id, records);
        if (record == null) {
            // Runs from before lineage was recorded still have their conversation on disk.
            String sessionId = resolveSession(id);
            var text = sessionId == null ? null
                    : liveText(sessionId, null, conversationsDir.resolve(sessionId + ".txt").toString(), tail, context);
            if (text == null) {
                return ToolResult.error("No task matches '" + id + "'. Run task_transcript without id to list recorded tasks.");
            }
            StringBuilder out = new StringBuilder(sessionId).append(" (no task record; transcript only)\n");
            appendTail(out, text, "");
            return ToolResult.success("task:" + sessionId, out.toString().stripTrailing(), Map.of("taskId", sessionId));
        }

        StringBuilder out = new StringBuilder();
        out.append(line(record)).append('\n');
        appendDetails(out, record, "  ");
        List<TaskRecord> children = children(record, records);
        var own = liveText(record.getTaskId(), record.getOutputPath(), record.getTranscriptPath(), tail, context);
        if (own != null) {
            out.append("  output:\n");
            appendTail(out, own, "    ");
        } else if (children.isEmpty() && record.isActive()) {
            out.append("  (no output yet)\n");
        }
        if (!children.isEmpty()) {
            int childTail = Math.max(MIN_CHILD_TAIL, tail / children.size());
            out.append("  subagents (").append(children.size()).append("):\n");
            for (TaskRecord child : children) appendChild(out, child, records, childTail, context, 2);
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("taskId", record.getTaskId());
        metadata.put("status", record.getStatus().name());
        metadata.put("children", children.stream().map(TaskRecord::getTaskId).toList());
        if (record.getSessionId() != null) metadata.put("sessionId", record.getSessionId());
        if (record.getUsageSnapshot() != null && !record.getUsageSnapshot().isBlank()) {
            metadata.put("usage", record.getUsageSnapshot());
        }
        return ToolResult.success("task:" + record.getTaskId(), out.toString().stripTrailing(), metadata);
    }

    private void appendChild(StringBuilder out, TaskRecord child, List<TaskRecord> records, int tail,
                             ToolContext context, int depth) {
        String indent = "  ".repeat(depth);
        out.append(indent).append("- ").append(line(child)).append('\n');
        appendDetails(out, child, indent + "  ");
        var text = liveText(child.getTaskId(), child.getOutputPath(), child.getTranscriptPath(), tail, context);
        if (text != null) appendTail(out, text, indent + "    ");
        if (depth >= MAX_DEPTH) return;
        for (TaskRecord grandchild : children(child, records)) {
            appendChild(out, grandchild, records, tail, context, depth + 1);
        }
    }

    private void appendDetails(StringBuilder out, TaskRecord record, String indent) {
        if (record.getParentTaskId() != null) out.append(indent).append("parent: ").append(record.getParentTaskId()).append('\n');
        if (record.getPromptSummary() != null) out.append(indent).append("prompt: ").append(oneLine(record.getPromptSummary())).append('\n');
        if (record.getOutputPath() != null) out.append(indent).append("log: ").append(record.getOutputPath()).append('\n');
        if (record.getTranscriptPath() != null) out.append(indent).append("transcript: ").append(record.getTranscriptPath()).append('\n');
        if (record.getUsageSnapshot() != null && !record.getUsageSnapshot().isBlank()) {
            // E6: the child's live usage (in/out/cache/context/budget keys) without parsing transcripts.
            out.append(indent).append("usage: ").append(oneLine(record.getUsageSnapshot())).append('\n');
        }
        if (record.isTerminal() && record.getResultSummary() != null) {
            out.append(indent).append("result: ").append(oneLine(record.getResultSummary())).append('\n');
        }
    }

    /**
     * Resolve the id a caller holds: a record id, a child's session id, the name of its process
     * log (proc-NNN), or a saved subagent name. Newest record wins a process id shared by sessions.
     */
    private TaskRecord resolve(String id, List<TaskRecord> records) {
        Map<String, TaskRecord> byId = index(records);
        if (byId.containsKey(id)) return byId.get(id);
        for (TaskRecord record : records) {
            if (id.equals(record.getSessionId())) return record;
        }
        for (TaskRecord record : records) {
            if (record.getOutputPath() != null
                    && Path.of(record.getOutputPath()).getFileName().toString().equals(id + ".log")) return record;
        }
        String sessionId = resolveSession(id);
        return sessionId == null ? null : byId.get(sessionId);
    }

    private String resolveSession(String id) {
        if (id.matches("[A-Za-z0-9_.-]+") && Files.isRegularFile(conversationsDir.resolve(id + ".txt"))) return id;
        var resolution = resumeService.resolve(id);
        return resolution.ok() ? resolution.metadata().sessionId() : null;
    }

    /**
     * The freshest view of a run, last {@code lines} lines: its in-process transcript when this
     * runtime owns it, else its live process log, else its saved transcript or snapshot, else
     * its resume ledger. Null when the run has written nothing yet.
     */
    private BackgroundProcessManager.TailResult liveText(String taskId, String outputPath, String transcriptPath,
                                                         int lines, ToolContext context) {
        SubagentRunner runner = context.getToolRegistry() == null ? null : context.getToolRegistry().getSubagentRunner();
        SubagentTranscript live = runner == null || taskId == null ? null : runner.transcriptOf(taskId);
        if (live != null) {
            String text = live.plainText();
            if (!text.isBlank()) return tail(text, lines);
        }
        BackgroundProcessManager.TailResult log = tailFile(outputPath, lines);
        if (log != null) return log;
        if (transcriptPath != null && transcriptPath.endsWith(".json")) {
            try {
                Path snapshot = Path.of(transcriptPath);
                if (Files.isRegularFile(snapshot)) {
                    String text = SubagentTranscript.readSnapshot(snapshot).plainText();
                    if (!text.isBlank()) return tail(text, lines);
                }
            } catch (IOException | RuntimeException ignored) {
                // An unreadable snapshot falls through to the ledger.
            }
        } else {
            BackgroundProcessManager.TailResult transcript = tailFile(transcriptPath, lines);
            if (transcript != null) return transcript;
        }
        if (taskId != null && taskId.startsWith("subagent-")) {
            var entries = resumeService.ledger(taskId);
            if (!entries.isEmpty()) {
                StringBuilder text = new StringBuilder();
                for (var entry : entries) {
                    text.append('[').append(entry.type.name().toLowerCase(Locale.ROOT)).append("] ")
                            .append(entry.content == null ? "" : entry.content.strip()).append('\n');
                }
                return tail(text.toString(), lines);
            }
        }
        return null;
    }

    private static BackgroundProcessManager.TailResult tailFile(String path, int lines) {
        if (path == null || path.isBlank()) return null;
        try {
            Path file = Path.of(path);
            if (!Files.isRegularFile(file)) return null;
            var raw = BackgroundProcessManager.tailOutputFile(file, lines * MAX_FRAGMENT_FACTOR);
            if (raw.lines().stream().allMatch(String::isBlank)) return null;
            List<String> kept = select(raw.lines(), lines);
            return new BackgroundProcessManager.TailResult(kept,
                    raw.omittedLines() + raw.lines().size() - kept.size());
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static BackgroundProcessManager.TailResult tail(String text, int lines) {
        List<String> all = Arrays.asList(text.stripTrailing().split("\\R", -1));
        List<String> kept = select(all, lines);
        return new BackgroundProcessManager.TailResult(kept, all.size() - kept.size());
    }

    /**
     * The last {@code lines} lines, extended back while they carry little text. A streaming
     * agent's log can hold one token per line, and forty of those say nothing.
     */
    static List<String> select(List<String> all, int lines) {
        int budget = lines * MIN_CHARS_PER_LINE;
        int maxLines = lines * MAX_FRAGMENT_FACTOR;
        int from = all.size();
        int chars = 0;
        while (from > 0) {
            int taken = all.size() - from;
            if (taken >= maxLines || (taken >= lines && chars >= budget)) break;
            from--;
            chars += all.get(from).strip().length();
        }
        return List.copyOf(all.subList(from, all.size()));
    }

    // ── formatting ───────────────────────────────────────────────────────

    private static String line(TaskRecord record) {
        StringBuilder line = new StringBuilder(record.getTaskId()).append(" [").append(record.getStatus()).append(']');
        line.append(' ').append(record.getTaskType() == null ? "task" : record.getTaskType());
        if (record.getAgentName() != null) line.append(" agent=").append(record.getAgentName());
        if (record.getRoleName() != null) line.append(" role=").append(record.getRoleName());
        if (record.getSubtaskName() != null) line.append(" subtask=").append(record.getSubtaskName());
        if (record.getCreatedAt() != null) {
            Instant end = record.isTerminal() && record.getCompletedAt() != null ? record.getCompletedAt() : Instant.now();
            line.append(' ').append(FormatUtils.formatDuration(Duration.between(record.getCreatedAt(), end)));
        }
        if (record.isActive() && record.getLastActivity() != null) {
            line.append(", active ").append(FormatUtils.formatDuration(Duration.between(record.getLastActivity(), Instant.now()))).append(" ago");
        }
        if (record.getDescription() != null) line.append(" \"").append(oneLine(record.getDescription())).append('"');
        return line.toString();
    }

    private static void appendTail(StringBuilder out, BackgroundProcessManager.TailResult tail, String indent) {
        if (tail.omittedLines() > 0) out.append(indent).append("… (").append(tail.omittedLines()).append(" earlier lines)\n");
        for (String line : tail.lines()) out.append(indent).append(line).append('\n');
    }

    private static String oneLine(String text) {
        String flat = text.replaceAll("\\s+", " ").strip();
        return flat.length() <= 200 ? flat : flat.substring(0, 199) + "…";
    }

    private static Map<String, TaskRecord> index(List<TaskRecord> records) {
        Map<String, TaskRecord> byId = new LinkedHashMap<>();
        for (TaskRecord record : records) byId.putIfAbsent(record.getTaskId(), record);
        return byId;
    }

    private static List<TaskRecord> children(TaskRecord parent, List<TaskRecord> records) {
        List<TaskRecord> children = new ArrayList<>();
        for (TaskRecord record : records) {
            if (parent.getTaskId().equals(record.getParentTaskId())) children.add(record);
        }
        children.sort(Comparator.comparing(TaskRecord::getCreatedAt, Comparator.nullsFirst(Comparator.naturalOrder())));
        return children;
    }
}
