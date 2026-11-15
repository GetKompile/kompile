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
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.coordination.ProcessCoordEntry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Read-only access to a tracked process's captured log: page through it, tail it, or
 * search it, without the shell. Resolves the same ids as {@code process} (local
 * {@code proc-NNN}, shared {@code session/proc-NNN}) plus a numeric OS PID.
 *
 * Actions:
 * <ul>
 *   <li><b>read</b> - Line-numbered page of the log from {@code offset} for {@code limit} lines</li>
 *   <li><b>tail</b> - The last {@code tail_lines} lines</li>
 *   <li><b>search</b> - Lines containing a literal {@code query} (case-insensitive by default)</li>
 *   <li><b>grep</b> - Lines matching a regex {@code pattern}, with optional context</li>
 * </ul>
 */
public class ProcessLogTool implements CliTool {

    private static final int DEFAULT_READ_LINES = 200;
    private static final int DEFAULT_TAIL_LINES = 100;
    private static final int MAX_LINES = 2_000;
    private static final int DEFAULT_MAX_MATCHES = 100;
    private static final int MAX_MATCHES = 1_000;
    private static final int MAX_CONTEXT_LINES = 20;
    private static final int MAX_LINE_CHARS = 2_000;

    private final BackgroundProcessManager processManager;
    private final CoordinationStateManager coordinator;

    public ProcessLogTool(BackgroundProcessManager processManager, CoordinationStateManager coordinator) {
        this.processManager = processManager;
        this.coordinator = coordinator;
    }

    @Override
    public String id() { return "process_log"; }

    @Override
    public String description() {
        return "Read, search, or grep the captured log of a tracked background process (the ids `process list` "
                + "shows: proc-001, session/proc-001, or a numeric OS PID). Actions: read (line-numbered page from "
                + "offset, default 200 lines, max 2000), tail (last tail_lines, default 100), search (literal query, "
                + "case-insensitive by default), grep (regex pattern, case-sensitive by default; context_lines adds "
                + "surrounding lines). search/grep scan from offset and cap output at max_matches while still counting "
                + "every match. Snapshots only — to wait for a process to exit use `process action=monitor`.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectMapper om = JsonUtils.standardMapper();
        ObjectNode schema = om.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");

        ObjectNode action = props.putObject("action");
        action.put("type", "string");
        action.put("description", "read, tail, search, or grep");
        action.putArray("enum").add("read").add("tail").add("search").add("grep");

        ObjectNode processId = props.putObject("process_id");
        processId.put("type", "string");
        processId.put("description", "Process ID (proc-001, session/proc-001) or numeric OS PID");

        ObjectNode offset = props.putObject("offset");
        offset.put("type", "integer");
        offset.put("description", "1-based line to start from (read, search, grep). Default 1");

        ObjectNode limit = props.putObject("limit");
        limit.put("type", "integer");
        limit.put("description", "Lines to return for read (default 200, max 2000)");

        ObjectNode tailLines = props.putObject("tail_lines");
        tailLines.put("type", "integer");
        tailLines.put("description", "Lines to return for tail (default 100, max 2000)");

        ObjectNode query = props.putObject("query");
        query.put("type", "string");
        query.put("description", "Literal text to find (search)");

        ObjectNode pattern = props.putObject("pattern");
        pattern.put("type", "string");
        pattern.put("description", "Java regex to match (grep)");

        ObjectNode caseInsensitive = props.putObject("case_insensitive");
        caseInsensitive.put("type", "boolean");
        caseInsensitive.put("description", "Override case sensitivity (search defaults true, grep false)");

        ObjectNode contextLines = props.putObject("context_lines");
        contextLines.put("type", "integer");
        contextLines.put("description", "Lines of context around each match (search, grep; max 20)");

        ObjectNode maxMatches = props.putObject("max_matches");
        maxMatches.put("type", "integer");
        maxMatches.put("description", "Matches to show (search, grep; default 100, max 1000)");

        schema.putArray("required").add("action").add("process_id");
        return schema;
    }

    @Override
    public String permissionKey() { return "process_log"; }

    @Override
    public McpToolAnnotations mcpAnnotations() { return McpToolAnnotations.READ_ONLY; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        String action = params.path("action").asText("");
        if (action.isEmpty()) {
            return ToolResult.error("action is required");
        }
        String processId = params.path("process_id").asText("").trim();
        if (processId.isEmpty()) {
            return ToolResult.error("process_id is required");
        }
        Target target = resolve(processId);
        if (target == null) {
            return ToolResult.error("Process not found: " + processId);
        }
        try {
            return switch (action) {
                case "read" -> executeRead(target, params);
                case "tail" -> executeTail(target, params);
                case "search" -> executeSearch(target, params, params.path("query").asText(""), true, "search");
                case "grep" -> executeSearch(target, params, params.path("pattern").asText(""), false, "grep");
                default -> ToolResult.error("Unknown action: " + action + ". Valid actions: read, tail, search, grep");
            };
        } catch (IOException e) {
            return ToolResult.error("Error reading log for " + target.id() + " (" + target.logFile() + "): "
                    + e.getMessage());
        }
    }

    private record Target(String id, Path logFile, String header) { }

    private Target resolve(String processId) {
        if (processManager != null) {
            BackgroundProcessManager.ProcessEntry entry = processManager.get(processId);
            if (entry == null && isPid(processId)) {
                long pid = Long.parseLong(processId);
                entry = processManager.listAll().stream()
                        .filter(candidate -> candidate.getPid() == pid)
                        .findFirst().orElse(null);
            }
            if (entry != null) {
                return new Target(entry.getId(), entry.getOutputFile(),
                        ProcessManagementTool.localOutputHeader(entry, "log"));
            }
        }
        ProcessCoordEntry shared = ProcessManagementTool.findSharedProcess(coordinator, processId);
        if (shared == null) return null;
        String path = shared.getOutputFile();
        return new Target(shared.getProcessId(), path == null || path.isBlank() ? null : Path.of(path),
                ProcessManagementTool.sharedOutputHeader(shared, "log"));
    }

    private ToolResult executeRead(Target target, JsonNode params) throws IOException {
        if (missing(target)) return noOutput(target, "read");
        long start = Math.max(1, params.path("offset").asLong(1));
        int limit = bounded(params.path("limit").asInt(DEFAULT_READ_LINES), DEFAULT_READ_LINES, MAX_LINES);
        StringBuilder body = new StringBuilder();
        long total = 0;
        long last = 0;
        try (BufferedReader reader = open(target.logFile())) {
            String line;
            while ((line = reader.readLine()) != null) {
                total++;
                if (total >= start && total < start + limit) {
                    appendLine(body, total, '\t', line);
                    last = total;
                }
            }
        }
        StringBuilder out = new StringBuilder(target.header());
        if (last == 0) {
            out.append(total == 0 ? "(no output)" : "(offset " + start + " is past the end; log has " + total + " lines)");
        } else {
            out.append(body);
            out.append("--- lines ").append(start).append('-').append(last).append(" of ").append(total);
            if (last < total) out.append(" (continue with offset=").append(last + 1).append(')');
        }
        return ToolResult.success("process_log read " + target.id(), out.toString().stripTrailing(),
                metadata(target, "read", total, Map.of("offset", start, "returned", last == 0 ? 0 : last - start + 1)));
    }

    private ToolResult executeTail(Target target, JsonNode params) throws IOException {
        if (missing(target)) return noOutput(target, "tail");
        int tailLines = bounded(params.path("tail_lines").asInt(DEFAULT_TAIL_LINES), DEFAULT_TAIL_LINES, MAX_LINES);
        Deque<String> tail = new ArrayDeque<>();
        long total = 0;
        try (BufferedReader reader = open(target.logFile())) {
            String line;
            while ((line = reader.readLine()) != null) {
                total++;
                tail.addLast(line);
                if (tail.size() > tailLines) tail.removeFirst();
            }
        }
        StringBuilder out = new StringBuilder(target.header());
        if (total == 0) {
            out.append("(no output)");
        } else {
            long number = total - tail.size() + 1;
            if (number > 1) out.append("... (").append(number - 1).append(" earlier lines; read with offset)\n");
            for (String line : tail) appendLine(out, number++, '\t', line);
        }
        return ToolResult.success("process_log tail " + target.id(), out.toString().stripTrailing(),
                metadata(target, "tail", total, Map.of("returned", tail.size())));
    }

    private ToolResult executeSearch(Target target, JsonNode params, String needle, boolean literal,
                                     String action) throws IOException {
        if (needle.isEmpty()) {
            return ToolResult.error((literal ? "query" : "pattern") + " is required for " + action + " action");
        }
        boolean ignoreCase = params.path("case_insensitive").asBoolean(literal);
        final Pattern matcher;
        try {
            matcher = Pattern.compile(literal ? Pattern.quote(needle) : needle,
                    ignoreCase ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0);
        } catch (PatternSyntaxException e) {
            return ToolResult.error("Invalid regex pattern: " + e.getDescription());
        }
        if (missing(target)) return noOutput(target, action);
        long start = Math.max(1, params.path("offset").asLong(1));
        int context = Math.max(0, Math.min(params.path("context_lines").asInt(0), MAX_CONTEXT_LINES));
        int maxMatches = bounded(params.path("max_matches").asInt(DEFAULT_MAX_MATCHES), DEFAULT_MAX_MATCHES, MAX_MATCHES);

        StringBuilder body = new StringBuilder();
        Deque<String> before = new ArrayDeque<>();
        long total = 0;
        long matches = 0;
        long lastPrinted = 0;
        int afterRemaining = 0;
        try (BufferedReader reader = open(target.logFile())) {
            String line;
            while ((line = reader.readLine()) != null) {
                long number = ++total;
                if (number < start) continue;
                boolean match = matcher.matcher(line).find();
                if (match) matches++;
                if (match && matches <= maxMatches) {
                    long firstShown = number - before.size();
                    if (context > 0 && lastPrinted > 0 && firstShown > lastPrinted + 1) body.append("--\n");
                    for (String previous : before) appendLine(body, firstShown++, '-', previous);
                    before.clear();
                    appendLine(body, number, ':', line);
                    lastPrinted = number;
                    afterRemaining = context;
                } else if (afterRemaining > 0) {
                    appendLine(body, number, '-', line);
                    lastPrinted = number;
                    afterRemaining--;
                } else if (context > 0 && matches < maxMatches) {
                    before.addLast(line);
                    if (before.size() > context) before.removeFirst();
                }
            }
        }
        StringBuilder out = new StringBuilder(target.header());
        String scope = start > 1 ? " from line " + start : "";
        if (matches == 0) {
            out.append("No matches for ").append(literal ? "\"" + needle + "\"" : "/" + needle + "/")
                    .append(scope).append(" in ").append(total).append(" lines");
        } else {
            out.append(body);
            out.append("--- ").append(matches).append(matches == 1 ? " match" : " matches").append(scope)
                    .append(" in ").append(total).append(" lines");
            if (matches > maxMatches) {
                out.append(" (showing first ").append(maxMatches)
                        .append("; raise max_matches or narrow with offset)");
            }
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("matches", matches);
        extra.put("shown", Math.min(matches, maxMatches));
        extra.put("offset", start);
        return ToolResult.success("process_log " + action + " " + target.id(), out.toString().stripTrailing(),
                metadata(target, action, total, extra));
    }

    private static boolean missing(Target target) {
        return target.logFile() == null || !Files.isRegularFile(target.logFile());
    }

    private static ToolResult noOutput(Target target, String action) {
        return ToolResult.success("process_log " + action + " " + target.id(),
                target.header() + "(no output captured yet)",
                metadata(target, action, 0, Map.of()));
    }

    /** Lenient decoding: a stray non-UTF-8 byte in a build log must not fail the whole read. */
    private static BufferedReader open(Path file) throws IOException {
        return new BufferedReader(new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8));
    }

    private static void appendLine(StringBuilder sb, long number, char separator, String line) {
        sb.append(String.format("%6d", number)).append(separator);
        if (line.length() > MAX_LINE_CHARS) {
            sb.append(line, 0, MAX_LINE_CHARS)
                    .append(" ... [").append(line.length() - MAX_LINE_CHARS).append(" chars truncated]");
        } else {
            sb.append(line);
        }
        sb.append('\n');
    }

    private static Map<String, Object> metadata(Target target, String action, long totalLines,
                                                Map<String, Object> extra) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("processId", target.id());
        metadata.put("action", action);
        metadata.put("logFile", target.logFile() == null ? "" : target.logFile().toString());
        metadata.put("totalLines", totalLines);
        metadata.putAll(extra);
        return metadata;
    }

    private static int bounded(int requested, int fallback, int max) {
        if (requested <= 0) return fallback;
        return Math.min(requested, max);
    }

    private static boolean isPid(String value) {
        return !value.isEmpty() && value.length() < 19 && value.chars().allMatch(Character::isDigit);
    }
}
