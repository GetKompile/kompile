/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.agent.SessionEnvironment;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Throwaway, transcript-scoped log of agent progress reports. An agent posts the summary it
 * would otherwise only return in its final message (or lose to compaction), and the user
 * reads it back with {@code /progress-reports [n]}. The log is bounded to the newest
 * {@link #MAX_ENTRIES} reports, never indexed, and only ever addresses the current transcript.
 *
 * <p>A subagent launched by a task tool posts into its orchestrator's log, tagged
 * {@code source=subagent} with its run id; the task tools' exit gate looks for that report
 * before accepting the subagent's exit, and {@code /progress-reports-subagents} lists them.
 */
public class ProgressTool implements CliTool {

    static final int MAX_ENTRIES = 50;
    static final int MAX_READ = MAX_ENTRIES;
    static final int MAX_SUMMARY_CHARS = 64_000;
    public static final String SOURCE_AGENT = "agent";
    public static final String SOURCE_SUBAGENT = "subagent";
    private static final String SUBAGENT_DEPTH_ENV = "KOMPILE_SUBAGENT_DEPTH";
    /** A managed child's own task id (it records its delegations under it). */
    private static final String SUBAGENT_RUN_ENV = "KOMPILE_PARENT_TASK_ID";
    private static final String SUBAGENT_NAME_ENV = "KOMPILE_AGENT_NAME";
    /** The orchestrator log a managed child's reports go to, when its launcher named one. */
    private static final String SUBAGENT_REPORT_SESSION_ENV = "KOMPILE_PROGRESS_SESSION_ID";
    private static final String SESSION_PROGRESS_SUFFIX = ".progress.jsonl";
    private static final Object PROCESS_LOCK = new Object();
    private static final ObjectMapper OM = JsonUtils.standardMapper();

    /** One posted report; {@code seq} increases monotonically within a transcript. */
    public record Report(long seq, String at, String agent, String title, String summary,
                         String source, String runId) {
        public boolean fromSubagent() { return SOURCE_SUBAGENT.equals(source); }
    }

    /** Who is posting, and into which session's log. */
    record Origin(String sessionId, String source, String runId, String agent) { }

    @Override
    public String id() { return "progress"; }

    @Override
    public String description() {
        return "Throwaway progress-report log for the current transcript session. " +
                "action=post (default) records a report: put your full summary in `summary` " +
                "(findings, what changed, what is left, blockers), an optional short `title`, and your " +
                "`agent` name. Post whenever you finish a delegated task or a milestone, BEFORE your final " +
                "message, so the summary survives compaction and lost subagent output. A subagent launched " +
                "by task/multi_task/quorum_task MUST post before it finishes: its exit is held until it does, " +
                "and its report is tagged as a subagent report in the orchestrator's log. " +
                "action=read returns the newest `n` reports (default 1 = the last report); `source=subagent` " +
                "lists only subagent reports, `run_id` one subagent run's. The user reads the same log with " +
                "/progress-reports [n] and /progress-reports-subagents [n]. Only the newest " + MAX_ENTRIES +
                " reports are kept; it is not memory — use `memory` for durable facts.";
    }

    @Override
    public String compactHint() {
        return "Session report log: action=post summary=<full report> title? agent? (post before finishing; " +
                "task subagents MUST); action=read n=1 source=all|subagent|agent run_id? (newest first). " +
                "User: /progress-reports [n], /progress-reports-subagents [n].";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = OM.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        ObjectNode action = props.putObject("action");
        action.put("type", "string");
        action.putArray("enum").add("post").add("read");
        action.put("description", "post (default) records a report; read returns the newest n reports.");
        props.putObject("summary").put("type", "string")
                .put("description", "post: the full report — findings, changes, open items, blockers.");
        props.putObject("title").put("type", "string")
                .put("description", "post: optional one-line headline.");
        props.putObject("agent").put("type", "string")
                .put("description", "post: optional reporting agent name (e.g. explore-deep, reviewer-1).");
        props.putObject("n").put("type", "integer").put("minimum", 1).put("maximum", MAX_READ)
                .put("description", "read: number of newest reports to return (default 1).");
        ObjectNode source = props.putObject("source");
        source.put("type", "string");
        source.putArray("enum").add("all").add(SOURCE_SUBAGENT).add(SOURCE_AGENT);
        source.put("description", "read: all (default), subagent (reports posted by task subagents), or agent.");
        props.putObject("run_id").put("type", "string")
                .put("description", "read: only reports from this subagent run (the task id in a task result).");
        schema.putArray("required");
        return schema;
    }

    @Override
    public String permissionKey() { return "progress"; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        String action = actionOf(params);
        switch (action) {
            case "post" -> {
                context.checkPermission(permissionKey(), "Post progress report");
                String summary = params.path("summary").asText("").strip();
                if (summary.isEmpty()) {
                    return ToolResult.error("progress post requires a non-empty `summary`.");
                }
                Origin origin = originOf(context);
                String agent = params.path("agent").asText("").strip();
                try {
                    Report report = post(origin.sessionId(), agent.isEmpty() ? origin.agent() : agent,
                            params.path("title").asText(""), summary, origin.source(), origin.runId());
                    return ToolResult.success("Progress report #" + report.seq() + " recorded"
                            + (report.title().isEmpty() ? "" : ": " + report.title())
                            + (report.fromSubagent() ? " (subagent run " + report.runId() + ")" : "")
                            + ". The user can read it with /progress-reports.");
                } catch (IOException e) {
                    return ToolResult.error("Failed to record progress report: " + e.getMessage());
                }
            }
            case "read" -> {
                int n = params.path("n").asInt(1);
                if (n < 1 || n > MAX_READ) {
                    return ToolResult.error("n must be between 1 and " + MAX_READ + ".");
                }
                String source = params.path("source").asText("all").trim().toLowerCase(Locale.ROOT);
                if (!List.of("all", SOURCE_SUBAGENT, SOURCE_AGENT).contains(source)) {
                    return ToolResult.error("source must be all, subagent or agent.");
                }
                String runId = params.path("run_id").asText("").trim();
                List<Report> reports = latest(reportSessionFor(context), n, report ->
                        ("all".equals(source) || source.equals(report.source()))
                                && (runId.isEmpty() || runId.equals(report.runId())));
                boolean filtered = !"all".equals(source) || !runId.isEmpty();
                return ToolResult.success(!reports.isEmpty() ? format(reports) : filtered
                        ? "No progress reports in this session match that source/run_id."
                        : "No progress reports in this session yet.");
            }
            default -> {
                return ToolResult.error("Unknown action '" + action + "'. Use post or read.");
            }
        }
    }

    /** Whether these arguments post a report (the action defaults to post when a summary is given). */
    public static boolean isPost(JsonNode params) {
        return "post".equals(actionOf(params));
    }

    private static String actionOf(JsonNode params) {
        if (params == null) return "read";
        String action = params.path("action").asText("").trim().toLowerCase(Locale.ROOT);
        if (!action.isEmpty()) return action;
        return params.hasNonNull("summary") ? "post" : "read";
    }

    /**
     * The log this context's reports go to and that its own children report into: an
     * in-process subagent's bound orchestrator session, otherwise this transcript session.
     */
    public static String reportSessionFor(ToolContext context) {
        if (context != null && context.getProgressSessionId() != null) return context.getProgressSessionId();
        return TodoWriteTool.resolveSessionId(context, null);
    }

    static Origin originOf(ToolContext context) {
        String sessionId = reportSessionFor(context);
        if (context != null && context.getProgressRunId() != null) {
            String agent = context.getAgent() == null ? "" : context.getAgent().getName();
            return new Origin(sessionId, SOURCE_SUBAGENT, context.getProgressRunId(), agent);
        }
        // A managed CLI child's tools (its own MCP server, or a loopback session of the
        // parent's) run under the launch environment the task tool gave it.
        String runId = SessionEnvironment.get(SUBAGENT_RUN_ENV);
        if (subagentDepth() > 0 && runId != null && !runId.isBlank()) {
            String agent = SessionEnvironment.getOrDefault(SUBAGENT_NAME_ENV, "");
            String reportSession = SessionEnvironment.get(SUBAGENT_REPORT_SESSION_ENV);
            return new Origin(reportSession != null && !reportSession.isBlank() ? reportSession.trim() : sessionId,
                    SOURCE_SUBAGENT, runId.trim(), agent);
        }
        return new Origin(sessionId, SOURCE_AGENT, "", "");
    }

    /**
     * The launch environment that makes a provider-run child's own Kompile tools (the MCP server
     * Claude Code, OpenCode or agy starts with its environment) post as subagent run
     * {@code runId} into {@code reportSessionId}'s log, where the runner's exit gate and
     * {@code source=subagent} reads look. In-process tools get the same binding through
     * {@link ToolContext#bindProgressReport}.
     */
    public static Map<String, String> subagentEnvironment(String reportSessionId, String runId, String agentName) {
        Map<String, String> env = new LinkedHashMap<>();
        if (runId != null && !runId.isBlank()) env.put(SUBAGENT_RUN_ENV, runId.strip());
        if (agentName != null && !agentName.isBlank()) env.put(SUBAGENT_NAME_ENV, agentName.strip());
        if (reportSessionId != null && !reportSessionId.isBlank()) {
            env.put(SUBAGENT_REPORT_SESSION_ENV, reportSessionId.strip());
        }
        return env;
    }

    private static int subagentDepth() {
        try {
            return Integer.parseInt(SessionEnvironment.getOrDefault(SUBAGENT_DEPTH_ENV, "0").trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Append an orchestrator-side report (no subagent run). */
    public static Report post(String sessionId, String agent, String title, String summary) throws IOException {
        return post(sessionId, agent, title, summary, SOURCE_AGENT, "");
    }

    /** Append a report to the session's log, keeping only the newest {@link #MAX_ENTRIES}. */
    public static Report post(String sessionId, String agent, String title, String summary,
                              String source, String runId) throws IOException {
        Path file = sessionProgressPath(sessionId);
        Files.createDirectories(file.getParent());
        Path lockFile = file.resolveSibling("." + file.getFileName() + ".lock");
        String body = summary.length() > MAX_SUMMARY_CHARS
                ? summary.substring(0, MAX_SUMMARY_CHARS) + "\n…[truncated]" : summary;
        synchronized (PROCESS_LOCK) {
            try (FileChannel channel = FileChannel.open(lockFile,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = channel.lock()) {
                List<Report> reports = load(file);
                long seq = reports.isEmpty() ? 1 : reports.get(reports.size() - 1).seq() + 1;
                Report report = new Report(seq, Instant.now().toString(), strip(agent), strip(title), body,
                        SOURCE_SUBAGENT.equals(source) ? SOURCE_SUBAGENT : SOURCE_AGENT, strip(runId));
                reports.add(report);
                if (reports.size() > MAX_ENTRIES) {
                    reports = new ArrayList<>(reports.subList(reports.size() - MAX_ENTRIES, reports.size()));
                }
                persist(file, reports);
                return report;
            }
        }
    }

    /** The newest {@code n} reports of a session, newest first. */
    public static List<Report> latest(String sessionId, int n) {
        return latest(sessionId, n, report -> true);
    }

    /** The newest {@code n} subagent reports of a session, newest first. */
    public static List<Report> latestSubagent(String sessionId, int n) {
        return latest(sessionId, n, Report::fromSubagent);
    }

    static List<Report> latest(String sessionId, int n, Predicate<Report> filter) {
        List<Report> reports = load(sessionProgressPath(sessionId));
        List<Report> newest = new ArrayList<>();
        for (int i = reports.size() - 1; i >= 0 && newest.size() < n; i--) {
            if (filter.test(reports.get(i))) newest.add(reports.get(i));
        }
        return newest;
    }

    /** Whether subagent run {@code runId} has posted a report into this session's log. */
    public static boolean hasRunReport(String sessionId, String runId) {
        return hasRunReport(sessionId, runId, null);
    }

    /** {@link #hasRunReport(String, String)} counting only reports posted at or after {@code since}. */
    public static boolean hasRunReport(String sessionId, String runId, Instant since) {
        if (runId == null || runId.isBlank()) return false;
        return !latest(sessionId, 1, report -> report.fromSubagent() && runId.equals(report.runId())
                && (since == null || !postedAt(report).isBefore(since))).isEmpty();
    }

    private static Instant postedAt(Report report) {
        try {
            return Instant.parse(report.at());
        } catch (RuntimeException unparsable) {
            return Instant.EPOCH;
        }
    }

    /** Outcome of {@link #command}: {@code valid=false} carries the usage line for a bad count. */
    public record CommandResult(boolean valid, String text) { }

    /**
     * {@code /progress-reports [n]} and {@code /progress-reports-subagents [n]}, shared by the
     * terminal and the web chat: the newest {@code n} (default 1) reports of the session, or only
     * those posted by task subagents.
     */
    public static CommandResult command(String arguments, String sessionId, boolean subagentsOnly) {
        String command = subagentsOnly ? "/progress-reports-subagents" : "/progress-reports";
        String arg = arguments == null ? "" : arguments.strip();
        int n = 1;
        if (!arg.isEmpty()) {
            try {
                n = Integer.parseInt(arg);
            } catch (NumberFormatException e) {
                n = 0;
            }
            if (n < 1) return new CommandResult(false, "Usage: " + command + " [n]  (n >= 1, default 1)");
        }
        List<Report> reports = subagentsOnly ? latestSubagent(sessionId, n) : latest(sessionId, n);
        if (reports.isEmpty()) {
            return new CommandResult(true, subagentsOnly ? "No subagent progress reports in the current session."
                    : "No progress reports in the current session.");
        }
        return new CommandResult(true, format(reports));
    }

    /** Plain-text rendering shared by the tool and {@code /progress-reports}. */
    public static String format(List<Report> reports) {
        StringBuilder out = new StringBuilder();
        for (Report report : reports) {
            if (!out.isEmpty()) out.append("\n\n");
            out.append("#").append(report.seq()).append(" · ").append(report.at());
            if (report.fromSubagent()) out.append(" · subagent ").append(report.runId());
            if (!report.agent().isEmpty()) out.append(" · ").append(report.agent());
            if (!report.title().isEmpty()) out.append(" — ").append(report.title());
            out.append('\n').append(report.summary());
        }
        return out.toString();
    }

    static Path sessionProgressPath(String sessionId) {
        String normalized = sessionId == null || sessionId.isBlank() ? "default" : sessionId.trim();
        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(
                normalized.getBytes(StandardCharsets.UTF_8));
        return KompileHome.homeDirectory().toPath().resolve("conversations")
                .resolve(encoded + SESSION_PROGRESS_SUFFIX).toAbsolutePath().normalize();
    }

    private static String strip(String value) {
        return value == null ? "" : value.strip();
    }

    private static List<Report> load(Path file) {
        List<Report> reports = new ArrayList<>();
        if (!Files.isRegularFile(file)) return reports;
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                try {
                    JsonNode node = OM.readTree(line);
                    reports.add(new Report(node.path("seq").asLong(), node.path("at").asText(""),
                            node.path("agent").asText(""), node.path("title").asText(""),
                            node.path("summary").asText(""), node.path("source").asText(SOURCE_AGENT),
                            node.path("run_id").asText("")));
                } catch (IOException malformed) {
                    // A torn or hand-edited line is dropped; the log is throwaway.
                }
            }
        } catch (IOException e) {
            return new ArrayList<>();
        }
        return reports;
    }

    private static void persist(Path file, List<Report> reports) throws IOException {
        StringBuilder out = new StringBuilder();
        for (Report report : reports) {
            // Built by hand — record bean reflection is unavailable in the native image.
            ObjectNode node = OM.createObjectNode();
            node.put("seq", report.seq());
            node.put("at", report.at());
            node.put("agent", report.agent());
            node.put("title", report.title());
            node.put("summary", report.summary());
            node.put("source", report.source());
            if (!report.runId().isEmpty()) node.put("run_id", report.runId());
            out.append(OM.writeValueAsString(node)).append('\n');
        }
        Path temporary = Files.createTempFile(file.getParent(), "." + file.getFileName() + ".", ".tmp");
        try {
            Files.writeString(temporary, out, StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
