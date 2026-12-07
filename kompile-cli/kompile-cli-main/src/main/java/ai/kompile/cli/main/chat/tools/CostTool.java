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
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.usage.UsageCostCommand;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Read-only MCP bridge to the token-usage cost report — the same data as the {@code /cost} chat
 * command and {@code kompile usage cost}, so an agent can check what the work it is doing costs
 * while a session is running.
 *
 * <p>It reuses {@link UsageCostCommand#reportFromArgs} verbatim: the window, grouping, dollar vs
 * quota view, the subagent/main split, and the agent/model/vendor/account filters all behave
 * exactly as they do on the command line. By default it scopes to the calling chat session and the
 * subagents it launched; set {@code scope="all"} for every session. Filter values are passed as
 * discrete arguments, so an account label with spaces is matched as one value.
 */
public class CostTool implements CliTool {

    private static final String TOOL_ID = "cost";

    private final ObjectMapper mapper;

    public CostTool(ObjectMapper mapper) {
        this.mapper = mapper == null ? JsonUtils.standardMapper() : mapper;
    }

    @Override
    public String id() {
        return TOOL_ID;
    }

    @Override
    public String description() {
        return "Token usage for journaled model requests — the same report as the /cost chat command: "
                + "subscription requests as their share of the quota window, API-key requests in dollars. "
                + "Scopes to this chat session and its subagents by default, over the whole session "
                + "(scope='all' for every session, last 24h). Options: window (24h, 7d, 30d, today, yesterday), or an exact from/to range; "
                + "group_by (session, subagent, agent, model, day, turn, vendor, account, source, tool, or a pair like 'turn,tool'); "
                + "quota=true for remaining-quota windows fitted from vendor readings instead of dollars; "
                + "role ('subagents' or 'main') to isolate delegated vs the launching chat's own spend; and "
                + "agent/model/vendor/account substring filters. format='json' for machine-readable output. "
                + "Use this to see what a task is costing, compare models or agents, or check quota burn.";
    }

    @Override
    public String compactHint() {
        return "Cost/usage report for journaled requests (like /cost). Defaults to this session + its subagents; "
                + "scope=all for everything. window=24h|7d|today|..., group_by=session|agent|model|day|vendor|account|source, "
                + "quota=true for quota windows, role=subagents|main, agent/model/vendor/account filters, format=json.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");

        prop(props, "window", "string",
                "Time window ending now: a duration like 24h, 7d, 30d, 2w, or 'today'/'yesterday'. "
                        + "Default: the whole session when scoped to one session, else 24h. Ignored when 'from' or 'to' is set.");
        prop(props, "from", "string",
                "Start of an exact range instead of window: a date (2026-11-21), a local time "
                        + "(2026-11-21T14:00), an instant, 'today' or 'yesterday'.");
        prop(props, "to", "string", "End of an exact range (default: now). A bare date includes that whole day.");

        ObjectNode scope = prop(props, "scope", "string",
                "'session' (default: this chat and the subagents it launched) or 'all' (every session).");
        scope.putArray("enum").add("session").add("all");
        prop(props, "session_id", "string",
                "Report a specific session id (and its subagents) instead of the calling session.");
        prop(props, "all_projects", "boolean",
                "Report every project rather than only the current working directory's project (default false).");

        prop(props, "group_by", "string",
                "Group rows by session, subagent, agent, model, day, turn, vendor, account, source or tool (preceding tool calls that fed each request); a comma adds a second "
                        + "dimension (e.g. 'turn,tool'). Default session.");
        prop(props, "quota", "boolean",
                "The full quota report: fitted rates (tokens per 1%) and each row's estimated share per window "
                        + "(default false).");

        ObjectNode role = prop(props, "role", "string",
                "'subagents' (only delegated requests), 'main' (only the launching chats' own), 'judge' (only judge/enforcer/direction requests), or 'any' (default).");
        role.putArray("enum").add("any").add("subagents").add("main").add("judge");

        prop(props, "agent", "string", "Only requests from an agent whose name contains this (comma-separated, case-insensitive).");
        prop(props, "model", "string", "Only requests whose model id contains this (comma-separated, case-insensitive).");
        prop(props, "vendor", "string", "Only requests on a provider route whose name contains this (comma-separated, case-insensitive).");
        prop(props, "account", "string", "Only requests charged to an account whose label contains this (comma-separated, case-insensitive).");

        ObjectNode format = prop(props, "format", "string", "'text' (default) or 'json'.");
        format.putArray("enum").add("text").add("json");

        return schema;
    }

    @Override
    public String permissionKey() {
        return "read";
    }

    @Override
    public McpToolAnnotations mcpAnnotations() {
        return McpToolAnnotations.READ_ONLY;
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        List<String> args = new ArrayList<>();

        String from = text(params, "from");
        String to = text(params, "to");
        String window = text(params, "window");
        if (from != null || to != null) {
            if (from != null) {
                args.add("--from");
                args.add(from);
            }
            if (to != null) {
                args.add("--to");
                args.add(to);
            }
        } else if (window != null) {
            switch (window.toLowerCase(Locale.ROOT)) {
                case "today" -> {
                    args.add("--from");
                    args.add("today");
                }
                case "yesterday" -> {
                    args.addAll(List.of("--from", "yesterday", "--to", "yesterday"));
                }
                default -> {
                    args.add("--since");
                    args.add(window);
                }
            }
        }

        boolean allProjects = params.path("all_projects").asBoolean(false);
        if (allProjects) args.add("--all-projects");

        String sessionId = text(params, "session_id");
        String scope = text(params, "scope");
        if (sessionId != null) {
            args.add("--session");
            args.add(sessionId);
        } else if (scope == null || scope.equalsIgnoreCase("session")) {
            String current = context == null ? null : context.getSessionId();
            if (current != null && !current.isBlank()) {
                args.add("--session");
                args.add(current);
            }
        }

        String groupBy = text(params, "group_by");
        if (groupBy != null) {
            args.add("--by");
            args.add(groupBy);
        }

        if (params.path("quota").asBoolean(false)) args.add("--quota");

        String role = text(params, "role");
        if (role != null) {
            if (role.equalsIgnoreCase("subagents")) args.add("--subagents");
            else if (role.equalsIgnoreCase("main")) args.add("--main");
            else if (role.equalsIgnoreCase("judge") || role.equalsIgnoreCase("judges")) args.add("--judge");
        }

        addFilter(args, "--agent", text(params, "agent"));
        addFilter(args, "--model", text(params, "model"));
        addFilter(args, "--vendor", text(params, "vendor"));
        addFilter(args, "--account", text(params, "account"));

        String format = text(params, "format");
        if (format != null && format.equalsIgnoreCase("json")) args.add("--json");

        Path workingDirectory = context == null ? null : context.getWorkingDirectory();
        String report = UsageCostCommand.reportFromArgs(args, workingDirectory, UsageCostCommand.defaultConversations());
        return ToolResult.success("Cost", report);
    }

    private static void addFilter(List<String> args, String flag, String value) {
        if (value != null) {
            args.add(flag);
            args.add(value);
        }
    }

    private ObjectNode prop(ObjectNode props, String name, String type, String description) {
        ObjectNode node = props.putObject(name);
        node.put("type", type);
        node.put("description", description);
        return node;
    }

    private static String text(JsonNode params, String field) {
        JsonNode node = params == null ? null : params.get(field);
        if (node == null || node.isNull()) return null;
        String value = node.asText(null);
        return value == null || value.isBlank() ? null : value.strip();
    }
}
