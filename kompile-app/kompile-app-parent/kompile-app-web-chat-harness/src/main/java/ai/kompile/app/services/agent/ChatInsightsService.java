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

package ai.kompile.app.services.agent;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.insights.DiskInsights;
import ai.kompile.cli.insights.InsightReport;
import ai.kompile.cli.insights.Insights;
import ai.kompile.cli.insights.InsightsConfig;
import ai.kompile.cli.insights.InsightsQuery;
import ai.kompile.cli.insights.JudgeInsights;
import ai.kompile.cli.insights.MessageInsights;
import ai.kompile.cli.insights.MilestoneInsights;
import ai.kompile.cli.insights.TestMilestoneReader;
import ai.kompile.cli.insights.ToolUsageInsights;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The chat app's insights page: one topic's report over every session, as the CLI's
 * {@code insights} tool answers it. Judge verdicts, tool calls and test milestones are files on
 * this host, read here with the library the CLI reads them with. The topics only the CLI reads,
 * such as the project's crawls and graphs, and the overview of every topic, come from a
 * short-lived harness ({@link ChatHarnessClient#insightsReport}). Both read the project the chat
 * is bound to. The one thing written here is {@code insights.json}, the limits every report keeps to.
 */
@Service
public class ChatInsightsService {

    /** What a request that names no topic gets: every topic's headline. */
    static final String DEFAULT_TOPIC = Insights.OVERVIEW;
    /** The topics read here; the harness answers every other one. */
    static final Set<String> LOCAL_TOPICS =
            Set.of(JudgeInsights.TOPIC, ToolUsageInsights.TOPIC, MilestoneInsights.TOPIC, "disk", "messages");
    private static final Pattern TOPIC = Pattern.compile("[a-z][a-z0-9_-]{0,63}");
    private static final Pattern SESSION_SELECTOR = Pattern.compile("(?:^|\\s)session:\\S+");
    private static final Pattern TIMELINE_SESSION_ARGS = Pattern.compile("^(?:tokens(?:\\s|$)|next$|inspect:|.*(?:^|\\s)(?:session|run|kind|outcome|limit):)");
    private static final Set<String> DASHBOARD_TOPICS = Set.of(
            "summary", "tools", "judge", "tests", "disk", "messages",
            "crawl", "graph", "tokens", "tasks", "processes", "timeline");
    private static final Set<String> INSIGHTS_BACKED_DASHBOARD_TOPICS = Set.of(
            "tools", "judge", "tests", "disk", "messages", "crawl", "graph");
    /** The harness's bound on a question (web-json {@code insightsQuestion}). */
    private static final int MAX_QUESTION_CHARS = 1_000;
    private static final int MAX_TODO_SESSION_FILES = 25;
    private static final int MAX_TODO_ITEMS = 100;
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private final ChatHarnessClient harnessClient;
    private final BiFunction<Path, InsightsConfig, Insights> localInsights;
    private final Supplier<Path> configFile;
    private final Clock clock;
    private final HarnessProcessesWebService processesService;
    private final HarnessStorageWebService storageService;

    @Autowired
    public ChatInsightsService(ChatHarnessClient harnessClient,
                               @Autowired(required = false) HarnessProcessesWebService processesService,
                               @Autowired(required = false) HarnessStorageWebService storageService) {
        this(harnessClient, ChatInsightsService::localInsights, InsightsConfig::configFile,
                Clock.systemDefaultZone(), processesService, storageService);
    }

    public ChatInsightsService(ChatHarnessClient harnessClient) {
        this(harnessClient, null, null);
    }

    ChatInsightsService(ChatHarnessClient harnessClient, BiFunction<Path, InsightsConfig, Insights> localInsights,
                        Supplier<Path> configFile, Clock clock) {
        this(harnessClient, localInsights, configFile, clock, null, null);
    }

    ChatInsightsService(ChatHarnessClient harnessClient, BiFunction<Path, InsightsConfig, Insights> localInsights,
                        Supplier<Path> configFile, Clock clock,
                        HarnessProcessesWebService processesService,
                        HarnessStorageWebService storageService) {
        this.harnessClient = harnessClient;
        this.localInsights = localInsights;
        this.configFile = configFile;
        this.clock = clock;
        this.processesService = processesService;
        this.storageService = storageService;
    }

    /**
     * One topic's report: {@code headline}, {@code text} and an optional {@code chart}, or
     * {@code available:false} with a {@code status} that says why its data cannot be read.
     *
     * @param topic            the topic; none means the overview
     * @param question         optional words that narrow the report, such as a window ("last 30
     *                         days") or a subject ("for bash")
     * @param workingDirectory the project whose milestones, crawls and graphs are read; none means
     *                         the one the chat is bound to
     * @throws IllegalArgumentException when the topic or question is invalid, or no source covers
     *                                  the topic
     * @throws IllegalStateException    when the harness that answers the topic is unavailable
     */
    public JsonNode report(String topic, String question, String workingDirectory) {
        String name = topic == null || topic.isBlank() ? DEFAULT_TOPIC : topic.strip().toLowerCase(Locale.ROOT);
        if (!TOPIC.matcher(name).matches()) {
            throw new IllegalArgumentException("Invalid insights topic");
        }
        String asked = question == null || question.isBlank() ? null : question.strip();
        if (asked != null && (asked.length() > MAX_QUESTION_CHARS
                || asked.chars().anyMatch(Character::isISOControl))) {
            throw new IllegalArgumentException("Invalid insights question");
        }
        if (!LOCAL_TOPICS.contains(name)) {
            if (harnessClient == null) {
                throw new IllegalStateException("Kompile CLI harness is unavailable");
            }
            return harnessClient.insightsReport(name, asked, workingDirectory);
        }
        Path workDir;
        try {
            workDir = KompileCliHarnessClient.resolveWorkingDirectory(workingDirectory);
        } catch (IOException | IllegalArgumentException invalid) {
            return unavailable(name, invalid.getMessage());
        }
        InsightsConfig config = InsightsConfig.load(configFile.get());
        InsightReport report;
        try {
            report = localInsights.apply(workDir, config).answer(InsightsQuery.parse(name, asked, List.of(),
                    clock.instant(), clock.getZone(), config.getDefaultWindowDays()));
        } catch (IOException | UncheckedIOException e) {
            return unavailable(name, "Could not read insights data: " + (e.getMessage() == null
                    || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage()));
        }
        ObjectNode data = JsonNodeFactory.instance.objectNode();
        data.put("menu", "insights");
        data.put("topic", report.getTopic());
        data.put("available", true);
        data.put("headline", report.getHeadline());
        data.put("text", config.appendWarning(report.getText()));
        if (report.getChart() != null) data.set("chart", report.getChart());
        if (report.getUsage() != null) data.set("usage", report.getUsage());
        return data;
    }

    /** Runs CLI {@code /cost [args]} headlessly for the web Cost & Usage query view. */
    public JsonNode costReport(String args, String sessionId, String workingDirectory) {
        if (harnessClient == null) {
            throw new IllegalStateException("Kompile CLI harness is unavailable");
        }
        String cleanArgs = sanitizeArgs(args, "cost");
        String cmd = cleanArgs.isEmpty() ? "/cost" : "/cost " + cleanArgs;
        return harnessClient.readOnlyReportCommand(cmd, sessionId, workingDirectory);
    }

    /** Runs CLI {@code /usage} headlessly to read active vendor account allowance and reset windows. */
    public JsonNode usageReport(String workingDirectory) {
        if (harnessClient == null) {
            throw new IllegalStateException("Kompile CLI harness is unavailable");
        }
        return harnessClient.readOnlyReportCommand("/usage", null, workingDirectory);
    }

    /**
     * Runs CLI {@code /dashboard <topic> [args]} headlessly for any CLI dashboard topic.
     *
     * <p>When no session is named (the default on the web Dashboard tab), project-wide data is read
     * instead of scoping to a synthetic empty session id, and structured companion fields (charts,
     * tool usage, storage overview, process inventory, tasks/subagent runs, summary cards) are
     * attached under {@code data} so the browser renders real data rather than raw CLI output alone.</p>
     */
    public JsonNode dashboardReport(String topic, String args, String sessionId, String workingDirectory) {
        if (harnessClient == null) {
            throw new IllegalStateException("Kompile CLI harness is unavailable");
        }
        String cleanTopic = topic == null || topic.isBlank()
                ? "summary" : topic.strip().toLowerCase(Locale.ROOT);
        if (!DASHBOARD_TOPICS.contains(cleanTopic)) {
            throw new IllegalArgumentException("Unknown dashboard topic: " + cleanTopic);
        }
        String cleanArgs = sanitizeArgs(args, "dashboard");
        String cmd = "/dashboard " + cleanTopic + (cleanArgs.isEmpty() ? "" : " " + cleanArgs);
        boolean sessionScoped = (sessionId != null && !sessionId.isBlank())
                || SESSION_SELECTOR.matcher(cleanArgs).find();
        if (sessionScoped) {
            return harnessClient.readOnlyReportCommand(cmd, sessionId, workingDirectory);
        }

        if ("summary".equals(cleanTopic)) {
            JsonNode overview = tryProjectSummary(cmd, cleanArgs, workingDirectory);
            if (overview != null) return overview;
            return harnessClient.readOnlyReportCommand(cmd, null, workingDirectory);
        }

        if (INSIGHTS_BACKED_DASHBOARD_TOPICS.contains(cleanTopic)) {
            JsonNode structured = tryInsightsDashboard(cleanTopic, cmd, cleanArgs, workingDirectory);
            if (structured != null) return structured;
            return harnessClient.readOnlyReportCommand(cmd, null, workingDirectory);
        }

        if ("tokens".equals(cleanTopic)) {
            JsonNode raw = harnessClient.readOnlyReportCommand(cmd, null, workingDirectory);
            return enrichTokensDashboard(raw, cleanArgs, workingDirectory);
        }

        if ("processes".equals(cleanTopic)) {
            JsonNode proc = tryProcessesDashboard(cmd, cleanArgs, workingDirectory);
            if (proc != null) return proc;
            return harnessClient.readOnlyReportCommand(cmd, null, workingDirectory);
        }

        if ("tasks".equals(cleanTopic)) {
            JsonNode tasks = tryProjectTasksDashboard(cmd, cleanArgs, workingDirectory);
            if (tasks != null) return tasks;
            return harnessClient.readOnlyReportCommand(cmd, null, workingDirectory);
        }

        if ("timeline".equals(cleanTopic)) {
            // Without an explicit session, /dashboard timeline defaults to the project token timeline
            // (which reads real project-wide journal data rather than a nonexistent synthetic session).
            String effectiveCmd = cleanArgs.isEmpty() || !TIMELINE_SESSION_ARGS.matcher(cleanArgs.toLowerCase(Locale.ROOT)).find()
                    ? "/dashboard timeline tokens" + (cleanArgs.isEmpty() ? "" : " " + cleanArgs)
                    : cmd;
            JsonNode raw = harnessClient.readOnlyReportCommand(effectiveCmd, null, workingDirectory);
            if (raw instanceof ObjectNode obj && obj.path("ok").asBoolean(false)) {
                ObjectNode data = obj.has("data") && obj.get("data").isObject()
                        ? (ObjectNode) obj.get("data") : obj.putObject("data");
                data.put("menu", "dashboard");
                data.put("topic", "timeline");
                if (effectiveCmd.contains(" timeline tokens")) {
                    data.put("mode", "tokens");
                    data.put("scope", "project token usage timeline");
                }
            }
            return raw;
        }

        return harnessClient.readOnlyReportCommand(cmd, null, workingDirectory);
    }

    private JsonNode tryProjectSummary(String cmd, String cleanArgs, String workingDirectory) {
        JsonNode overview;
        try {
            overview = report(Insights.OVERVIEW, cleanArgs.isEmpty() ? null : cleanArgs, workingDirectory);
        } catch (RuntimeException ignored) {
            return null;
        }
        if (overview == null || !overview.path("available").asBoolean(false)) {
            return null;
        }
        String text = overview.path("text").asText("");
        String headline = overview.path("headline").asText("Overview");
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.put("ok", true);
        out.put("command", cmd);
        out.put("status", "COMPLETED");
        out.put("text", text);
        ObjectNode data = out.putObject("data");
        data.put("menu", "dashboard");
        data.put("topic", "summary");
        data.put("scope", "all project sessions");
        data.put("headline", headline);
        ArrayNode cards = data.putArray("summaryCards");
        for (String line : text.split("\\R")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("Ask about one topic")) continue;
            int colon = trimmed.indexOf(':');
            if (colon <= 0) continue;
            String prefix = trimmed.substring(0, colon).strip();
            String body = trimmed.substring(colon + 1).strip();
            String mappedTopic = mapOverviewTopic(prefix);
            if (mappedTopic == null) continue;
            ObjectNode card = cards.addObject();
            card.put("topic", mappedTopic);
            card.put("label", prefix);
            card.put("headline", body);
        }
        return out;
    }

    private static String mapOverviewTopic(String prefix) {
        String lower = prefix.toLowerCase(Locale.ROOT);
        if (lower.startsWith("judge")) return "judge";
        if (lower.startsWith("tool")) return "tools";
        if (lower.startsWith("test")) return "tests";
        if (lower.startsWith("disk")) return "disk";
        if (lower.startsWith("message")) return "messages";
        if (lower.startsWith("crawl")) return "crawl";
        if (lower.startsWith("graph")) return "graph";
        return null;
    }

    private JsonNode tryInsightsDashboard(String topic, String cmd, String cleanArgs, String workingDirectory) {
        JsonNode insight;
        try {
            insight = report(topic, cleanArgs.isEmpty() ? null : cleanArgs, workingDirectory);
        } catch (RuntimeException ignored) {
            return null;
        }
        if (insight == null || !insight.path("available").asBoolean(false)) {
            return null;
        }
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.put("ok", true);
        out.put("command", cmd);
        out.put("status", "COMPLETED");
        out.put("text", insight.path("text").asText(""));
        ObjectNode data = out.putObject("data");
        data.put("menu", "dashboard");
        data.put("topic", topic);
        data.put("scope", "all project sessions");
        if (insight.hasNonNull("headline")) data.put("headline", insight.path("headline").asText());
        if (insight.hasNonNull("chart")) data.set("chart", insight.get("chart"));
        if (insight.hasNonNull("usage")) data.set("usage", insight.get("usage"));
        if ("disk".equals(topic) && storageService != null && cleanArgs.isEmpty()) {
            try {
                ObjectNode overview = storageService.overview(workingDirectory);
                if (overview != null && overview.path("ok").asBoolean(false)) {
                    data.set("storage", overview);
                }
            } catch (IOException | RuntimeException ignored) {
                // DiskInsights text remains complete even if storage overview scan fails.
            }
        }
        return out;
    }

    private JsonNode enrichTokensDashboard(JsonNode raw, String cleanArgs, String workingDirectory) {
        if (!(raw instanceof ObjectNode obj) || !obj.path("ok").asBoolean(false)) {
            return raw;
        }
        ObjectNode data = obj.has("data") && obj.get("data").isObject()
                ? (ObjectNode) obj.get("data") : obj.putObject("data");
        data.put("menu", "dashboard");
        data.put("topic", "tokens");
        data.put("scope", "all project sessions");
        try {
            String toolQuestion = cleanArgs.isEmpty() ? "tokens" : "tokens " + cleanArgs;
            JsonNode toolTokens = report(ToolUsageInsights.TOPIC, toolQuestion, workingDirectory);
            if (toolTokens != null && toolTokens.path("available").asBoolean(false)) {
                if (toolTokens.hasNonNull("headline")) data.put("toolHeadline", toolTokens.path("headline").asText());
                if (toolTokens.hasNonNull("text")) data.put("toolText", toolTokens.path("text").asText());
                if (toolTokens.hasNonNull("chart")) data.set("chart", toolTokens.get("chart"));
                if (toolTokens.hasNonNull("usage")) data.set("usage", toolTokens.get("usage"));
            }
        } catch (RuntimeException ignored) {
            // Keep the model token report intact if local tool-token scan fails.
        }
        return obj;
    }

    private JsonNode tryProcessesDashboard(String cmd, String cleanArgs, String workingDirectory) {
        if (processesService == null || !cleanArgs.isEmpty()) return null;
        ObjectNode list;
        try {
            list = processesService.list(workingDirectory, "all", "all");
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
        if (list == null || !list.path("ok").asBoolean(false)) return null;
        JsonNode summary = list.path("summary");
        StringBuilder text = new StringBuilder();
        text.append("Scope: processes: project and shared processes\n");
        text.append(String.format(Locale.ROOT,
                "Processes: %d total · %d running · %d completed · %d failed · %d killed · %d active agents · %d instances%n",
                summary.path("totalProcesses").asInt(0),
                summary.path("runningProcesses").asInt(0),
                summary.path("completedProcesses").asInt(0),
                summary.path("failedProcesses").asInt(0),
                summary.path("killedProcesses").asInt(0),
                summary.path("activeAgents").asInt(0),
                summary.path("registeredInstances").asInt(0)));
        JsonNode procs = list.path("processes");
        if (procs.isArray() && !procs.isEmpty()) {
            text.append("\n  ID                  STATE       KIND       PID     COMMAND\n");
            int limit = Math.min(procs.size(), 50);
            for (int i = 0; i < limit; i++) {
                JsonNode p = procs.get(i);
                text.append(String.format(Locale.ROOT, "  %-18s  %-10s  %-9s  %-6s  %s%n",
                        p.path("id").asText("-"),
                        p.path("state").asText("-"),
                        p.path("kind").asText("-"),
                        p.path("pid").asLong(0) > 0 ? String.valueOf(p.path("pid").asLong()) : "-",
                        p.path("description").asText(p.path("command").asText("-"))));
            }
        } else {
            text.append("\nNo background processes recorded for this project.\n");
        }
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.put("ok", true);
        out.put("command", cmd);
        out.put("status", "COMPLETED");
        out.put("text", text.toString());
        ObjectNode data = out.putObject("data");
        data.put("menu", "dashboard");
        data.put("topic", "processes");
        data.put("scope", "project and shared processes");
        data.set("processesReport", list);
        return out;
    }

    private JsonNode tryProjectTasksDashboard(String cmd, String cleanArgs, String workingDirectory) {
        if (!cleanArgs.isEmpty()) return null;
        if (processesService == null) return null;
        List<ObjectNode> items = readRecentSessionTodos();
        ObjectNode subagents = null;
        try {
            ObjectNode fetched = processesService.listSubagents(workingDirectory);
            if (fetched != null && fetched.path("ok").asBoolean(false)) {
                subagents = fetched;
            }
        } catch (IOException | RuntimeException ignored) {
        }
        int pending = 0, inProgress = 0, completed = 0, cancelled = 0;
        for (ObjectNode item : items) {
            switch (item.path("status").asText("pending")) {
                case "in_progress" -> inProgress++;
                case "completed" -> completed++;
                case "cancelled" -> cancelled++;
                default -> pending++;
            }
        }
        StringBuilder text = new StringBuilder();
        text.append("Scope: tasks: recent chat sessions and project subagents\n");
        text.append(String.format(Locale.ROOT,
                "Coverage: %d tasks across recent sessions (pending %d, in progress %d, completed %d, cancelled %d)%n",
                items.size(), pending, inProgress, completed, cancelled));
        if (items.isEmpty()) {
            text.append("\nNo persisted tasks found in recent sessions.\n");
        } else {
            text.append("\nTasks:\n");
            for (ObjectNode item : items) {
                text.append("  [").append(item.path("status").asText("pending")).append("] #")
                        .append(item.path("id").asText("")).append(' ')
                        .append(item.path("subject").asText(""));
                String sess = item.path("sessionId").asText("");
                if (!sess.isBlank()) text.append("  (").append(sess).append(')');
                text.append('\n');
            }
        }
        ArrayNode subagentRuns = JsonNodeFactory.instance.arrayNode();
        if (subagents != null) {
            JsonNode breakdowns = subagents.path("breakdowns");
            if (breakdowns.isArray()) {
                for (JsonNode b : breakdowns) {
                    ObjectNode run = subagentRuns.addObject();
                    run.put("taskId", b.path("id").asText(""));
                    run.put("agentName", b.path("label").asText(b.path("route").asText("-")));
                    run.put("model", b.path("model").asText(""));
                    run.put("status", b.path("stopReason").isTextual() ? b.path("stopReason").asText() : "recorded");
                    run.put("requests", b.path("requestCount").asInt(0));
                    run.put("inputTokens", b.path("inputTokens").asLong(0));
                    run.put("outputTokens", b.path("outputTokens").asLong(0));
                    run.put("totalTokens", b.path("billedTokens").asLong(
                            b.path("inputTokens").asLong(0) + b.path("outputTokens").asLong(0)));
                    if (b.has("costUsd") && b.get("costUsd").isNumber()) {
                        run.put("costUsd", b.get("costUsd").asDouble());
                    }
                    if (b.hasNonNull("parentSessionId")) {
                        run.put("parentSessionId", b.path("parentSessionId").asText());
                    }
                }
            }
            JsonNode durable = subagents.path("durableSubagents");
            if (durable.isArray() && !durable.isEmpty()) {
                text.append("\nDurable subagents: ").append(durable.size()).append('\n');
            }
            if (!subagentRuns.isEmpty()) {
                text.append("\nSubagent runs: ").append(subagentRuns.size()).append('\n');
            }
        }
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.put("ok", true);
        out.put("command", cmd);
        out.put("status", "COMPLETED");
        out.put("text", text.toString());
        ObjectNode data = out.putObject("data");
        data.put("menu", "dashboard");
        data.put("topic", "tasks");
        data.put("scope", "recent chat sessions and project subagents");
        ObjectNode counts = data.putObject("counts");
        counts.put("total", items.size());
        counts.put("pending", pending);
        counts.put("inProgress", inProgress);
        counts.put("completed", completed);
        counts.put("cancelled", cancelled);
        ArrayNode itemArray = data.putArray("items");
        items.forEach(itemArray::add);
        data.set("subagentRuns", subagentRuns);
        if (subagents != null && subagents.has("durableSubagents")) {
            data.set("durableSubagents", subagents.get("durableSubagents"));
        }
        return out;
    }

    private List<ObjectNode> readRecentSessionTodos() {
        Path conversations = KompileHome.homeDirectory().toPath().resolve("conversations");
        if (!Files.isDirectory(conversations, LinkOption.NOFOLLOW_LINKS)) return List.of();
        List<Path> todoFiles;
        try (Stream<Path> stream = Files.list(conversations)) {
            todoFiles = stream
                    .filter(p -> !Files.isSymbolicLink(p) && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> p.getFileName().toString().endsWith(".todos.json"))
                    .sorted(Comparator.comparingLong(ChatInsightsService::lastModifiedMillis).reversed())
                    .limit(MAX_TODO_SESSION_FILES)
                    .toList();
        } catch (IOException ignored) {
            return List.of();
        }
        List<ObjectNode> collected = new ArrayList<>();
        for (Path file : todoFiles) {
            if (collected.size() >= MAX_TODO_ITEMS) break;
            String fileName = file.getFileName().toString();
            String encoded = fileName.substring(0, fileName.length() - ".todos.json".length());
            String decodedSession = decodeSessionId(encoded);
            try {
                JsonNode root = MAPPER.readTree(file.toFile());
                JsonNode listNode = root.isArray() ? root : root.path("todos");
                if (!listNode.isArray()) continue;
                for (JsonNode entry : listNode) {
                    if (collected.size() >= MAX_TODO_ITEMS) break;
                    if (!entry.isObject()) continue;
                    String subject = entry.path("subject").asText(entry.path("content").asText(""));
                    if (subject.isBlank()) continue;
                    ObjectNode row = JsonNodeFactory.instance.objectNode();
                    row.put("id", entry.path("id").asText(""));
                    row.put("subject", subject);
                    row.put("status", entry.path("status").asText("pending"));
                    row.put("priority", entry.path("priority").asText("medium"));
                    if (!decodedSession.isBlank()) row.put("sessionId", decodedSession);
                    if (entry.hasNonNull("updatedAt")) row.put("updatedAt", entry.path("updatedAt").asText());
                    collected.add(row);
                }
            } catch (IOException | RuntimeException ignored) {
            }
        }
        // Order active work first: in_progress -> pending -> completed -> cancelled.
        collected.sort(Comparator.comparingInt(row -> statusRank(row.path("status").asText("pending"))));
        return collected;
    }

    private static int statusRank(String status) {
        return switch (status) {
            case "in_progress" -> 0;
            case "pending" -> 1;
            case "completed" -> 2;
            default -> 3;
        };
    }

    private static long lastModifiedMillis(Path path) {
        try {
            return Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis();
        } catch (IOException ignored) {
            return 0L;
        }
    }

    private static String decodeSessionId(String encoded) {
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
            return decoded.chars().allMatch(c -> c >= 32 && c < 127) ? decoded : encoded;
        } catch (IllegalArgumentException ignored) {
            return encoded;
        }
    }

    private static String sanitizeArgs(String raw, String label) {
        String clean = raw == null ? "" : raw.strip();
        if (clean.length() > MAX_QUESTION_CHARS || clean.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid " + label + " query arguments");
        }
        return clean;
    }

    /**
     * {@code insights.json}: the file, its settings, the defaults, and a {@code warning} when the
     * file could not be used. The file is named because a harness started with another data
     * directory ({@code kompile.data.dir}) reads its own.
     */
    public JsonNode settings() {
        Path file = configFile.get();
        return settingsView(file, InsightsConfig.load(file));
    }

    /**
     * Changes the settings {@code changes} names, keeps the others, and answers as
     * {@link #settings()} does. A file that could not be used is replaced.
     *
     * @throws IllegalArgumentException naming the first unknown key or invalid value; nothing is
     *                                  written then
     */
    public synchronized JsonNode saveSettings(JsonNode changes) throws IOException {
        Path file = configFile.get();
        InsightsConfig updated = InsightsConfig.load(file).withSettings(changes);
        updated.save(file);
        return settingsView(file, updated);
    }

    /** The sources the CLI's {@code insights} tool registers for these topics, over the same files. */
    static Insights localInsights(Path workDir, InsightsConfig config) {
        return new Insights()
                .register(new JudgeInsights(JudgeInsights.defaultSessionsRoot(), config))
                .register(new ToolUsageInsights(ToolUsageInsights.defaultToolCallsDir(), config))
                .register(new MilestoneInsights(TestMilestoneReader.storeDir(workDir),
                        TestMilestoneReader.storeDir(Path.of(System.getProperty("user.home"))), config))
                .register(new DiskInsights(KompileHome.homeDirectory().toPath(), null, workDir, config))
                .register(new MessageInsights(workDir.resolve(".kompile").resolve("coordination"), config));
    }

    private static ObjectNode settingsView(Path file, InsightsConfig config) {
        ObjectNode view = JsonNodeFactory.instance.objectNode();
        view.put("file", file.toAbsolutePath().toString());
        view.set("settings", config.toJson());
        view.set("defaults", InsightsConfig.defaults().toJson());
        if (config.getWarning() != null) view.put("warning", config.getWarning());
        return view;
    }

    private static ObjectNode unavailable(String topic, String status) {
        ObjectNode data = JsonNodeFactory.instance.objectNode();
        data.put("menu", "insights");
        data.put("topic", topic);
        data.put("available", false);
        data.put("status", status == null || status.isBlank() ? "The insights report is unavailable" : status);
        return data;
    }
}
