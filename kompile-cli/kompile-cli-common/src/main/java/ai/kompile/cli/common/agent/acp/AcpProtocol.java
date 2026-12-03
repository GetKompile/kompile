/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.common.agent.acp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Shared Agent Client Protocol (ACP) v1 constants, error codes, capability records,
 * and JSON serialization helpers used by both Kompile's ACP client and ACP agent server.
 */
public final class AcpProtocol {

    public static final int PROTOCOL_VERSION = 1;

    // ── Standard JSON-RPC 2.0 & ACP error codes ─────────────────────────────
    public static final int ERR_PARSE = -32700;
    public static final int ERR_INVALID_REQUEST = -32600;
    public static final int ERR_METHOD_NOT_FOUND = -32601;
    public static final int ERR_INVALID_PARAMS = -32602;
    public static final int ERR_INTERNAL = -32603;
    public static final int ERR_AUTH_REQUIRED = -32000;
    public static final int ERR_RESOURCE_NOT_FOUND = -32002;

    // ── Agent methods (Client -> Agent) ─────────────────────────────────────
    public static final String METHOD_INITIALIZE = "initialize";
    public static final String METHOD_AUTHENTICATE = "authenticate";
    public static final String METHOD_LOGOUT = "logout";
    public static final String METHOD_SESSION_NEW = "session/new";
    public static final String METHOD_SESSION_LOAD = "session/load";
    public static final String METHOD_SESSION_RESUME = "session/resume";
    public static final String METHOD_SESSION_LIST = "session/list";
    public static final String METHOD_SESSION_CLOSE = "session/close";
    public static final String METHOD_SESSION_DELETE = "session/delete";
    public static final String METHOD_SESSION_PROMPT = "session/prompt";
    public static final String METHOD_SESSION_CANCEL = "session/cancel";
    public static final String METHOD_SESSION_SET_MODE = "session/set_mode";
    public static final String METHOD_SESSION_SET_MODEL = "session/set_model";
    public static final String METHOD_SESSION_SET_CONFIG_OPTION = "session/set_config_option";

    // ── Client methods (Agent -> Client) ────────────────────────────────────
    public static final String METHOD_SESSION_UPDATE = "session/update";
    public static final String METHOD_SESSION_REQUEST_PERMISSION = "session/request_permission";
    public static final String METHOD_FS_READ_TEXT_FILE = "fs/read_text_file";
    public static final String METHOD_FS_WRITE_TEXT_FILE = "fs/write_text_file";
    public static final String METHOD_TERMINAL_CREATE = "terminal/create";
    public static final String METHOD_TERMINAL_OUTPUT = "terminal/output";
    public static final String METHOD_TERMINAL_WAIT_FOR_EXIT = "terminal/wait_for_exit";
    public static final String METHOD_TERMINAL_KILL = "terminal/kill";
    public static final String METHOD_TERMINAL_RELEASE = "terminal/release";

    // ── Protocol notifications ──────────────────────────────────────────────
    public static final String METHOD_CANCEL_REQUEST = "$/cancel_request";

    // ── Session update discriminators ───────────────────────────────────────
    public static final String UPDATE_USER_MESSAGE_CHUNK = "user_message_chunk";
    public static final String UPDATE_AGENT_MESSAGE_CHUNK = "agent_message_chunk";
    public static final String UPDATE_AGENT_THOUGHT_CHUNK = "agent_thought_chunk";
    public static final String UPDATE_TOOL_CALL = "tool_call";
    public static final String UPDATE_TOOL_CALL_UPDATE = "tool_call_update";
    public static final String UPDATE_PLAN = "plan";
    public static final String UPDATE_AVAILABLE_COMMANDS = "available_commands_update";
    public static final String UPDATE_CURRENT_MODE = "current_mode_update";
    public static final String UPDATE_CONFIG_OPTION = "config_option_update";
    public static final String UPDATE_SESSION_INFO = "session_info_update";
    public static final String UPDATE_USAGE = "usage_update";

    // ── Stop reasons ────────────────────────────────────────────────────────
    public static final String STOP_END_TURN = "end_turn";
    public static final String STOP_MAX_TOKENS = "max_tokens";
    public static final String STOP_MAX_TURN_REQUESTS = "max_turn_requests";
    public static final String STOP_REFUSAL = "refusal";
    public static final String STOP_CANCELLED = "cancelled";

    // ── Tool kinds ──────────────────────────────────────────────────────────
    public static final String TOOL_KIND_READ = "read";
    public static final String TOOL_KIND_EDIT = "edit";
    public static final String TOOL_KIND_DELETE = "delete";
    public static final String TOOL_KIND_MOVE = "move";
    public static final String TOOL_KIND_SEARCH = "search";
    public static final String TOOL_KIND_EXECUTE = "execute";
    public static final String TOOL_KIND_THINK = "think";
    public static final String TOOL_KIND_FETCH = "fetch";
    public static final String TOOL_KIND_SWITCH_MODE = "switch_mode";
    public static final String TOOL_KIND_OTHER = "other";

    // ── Tool statuses ───────────────────────────────────────────────────────
    public static final String TOOL_STATUS_PENDING = "pending";
    public static final String TOOL_STATUS_IN_PROGRESS = "in_progress";
    public static final String TOOL_STATUS_COMPLETED = "completed";
    public static final String TOOL_STATUS_FAILED = "failed";

    // ── Permission option kinds ─────────────────────────────────────────────
    public static final String PERM_ALLOW_ONCE = "allow_once";
    public static final String PERM_ALLOW_ALWAYS = "allow_always";
    public static final String PERM_REJECT_ONCE = "reject_once";
    public static final String PERM_REJECT_ALWAYS = "reject_always";

    private AcpProtocol() {}

    public record ImplementationInfo(String name, String title, String version) {
        public ImplementationInfo {
            name = name == null ? "" : name;
            title = title == null ? name : title;
            version = version == null ? "" : version;
        }
    }

    public record ClientCapabilities(boolean fsReadTextFile, boolean fsWriteTextFile, boolean terminal) {
        public static final ClientCapabilities NONE = new ClientCapabilities(false, false, false);
        public static final ClientCapabilities ALL = new ClientCapabilities(true, true, true);

        public ObjectNode toJson(ObjectMapper mapper) {
            ObjectNode root = mapper.createObjectNode();
            ObjectNode fs = root.putObject("fs");
            fs.put("readTextFile", fsReadTextFile);
            fs.put("writeTextFile", fsWriteTextFile);
            root.put("terminal", terminal);
            return root;
        }

        public static ClientCapabilities fromJson(JsonNode node) {
            if (node == null || !node.isObject()) return NONE;
            JsonNode fs = node.path("fs");
            return new ClientCapabilities(
                    fs.path("readTextFile").asBoolean(false),
                    fs.path("writeTextFile").asBoolean(false),
                    node.path("terminal").asBoolean(false));
        }
    }

    public record AgentCapabilities(
            boolean loadSession,
            boolean listSessions,
            boolean resumeSession,
            boolean closeSession,
            boolean deleteSession,
            boolean promptImage,
            boolean promptAudio,
            boolean promptEmbeddedContext,
            boolean mcpHttp,
            boolean mcpSse) {

        public static final AgentCapabilities EMPTY = new AgentCapabilities(
                false, false, false, false, false, false, false, false, false, false);

        public ObjectNode toJson(ObjectMapper mapper) {
            ObjectNode root = mapper.createObjectNode();
            root.put("loadSession", loadSession);
            ObjectNode prompt = root.putObject("promptCapabilities");
            prompt.put("image", promptImage);
            prompt.put("audio", promptAudio);
            prompt.put("embeddedContext", promptEmbeddedContext);
            ObjectNode mcp = root.putObject("mcpCapabilities");
            mcp.put("http", mcpHttp);
            mcp.put("sse", mcpSse);
            ObjectNode session = root.putObject("sessionCapabilities");
            if (listSessions) session.putObject("list");
            if (resumeSession) session.putObject("resume");
            if (closeSession) session.putObject("close");
            if (deleteSession) session.putObject("delete");
            return root;
        }

        public static AgentCapabilities fromJson(JsonNode node) {
            if (node == null || !node.isObject()) return EMPTY;
            JsonNode prompt = node.path("promptCapabilities");
            JsonNode mcp = node.path("mcpCapabilities");
            JsonNode session = node.path("sessionCapabilities");
            return new AgentCapabilities(
                    node.path("loadSession").asBoolean(false),
                    session.has("list") && !session.get("list").isNull(),
                    session.has("resume") && !session.get("resume").isNull(),
                    session.has("close") && !session.get("close").isNull(),
                    session.has("delete") && !session.get("delete").isNull(),
                    prompt.path("image").asBoolean(false),
                    prompt.path("audio").asBoolean(false),
                    prompt.path("embeddedContext").asBoolean(false),
                    mcp.path("http").asBoolean(false),
                    mcp.path("sse").asBoolean(false));
        }
    }

    public record SessionMode(String id, String name, String description) {
        public SessionMode {
            Objects.requireNonNull(id, "id");
            name = name == null || name.isBlank() ? id : name;
        }

        public ObjectNode toJson(ObjectMapper mapper) {
            ObjectNode node = mapper.createObjectNode();
            node.put("id", id);
            node.put("name", name);
            if (description != null && !description.isBlank()) {
                node.put("description", description);
            }
            return node;
        }

        public static SessionMode fromJson(JsonNode node) {
            if (node == null || !node.isObject()) return null;
            String id = node.path("id").asText("");
            if (id.isBlank()) return null;
            return new SessionMode(id, node.path("name").asText(id), node.path("description").asText(null));
        }
    }

    public record ConfigOptionValue(String value, String name, String description) {
        public ConfigOptionValue {
            Objects.requireNonNull(value, "value");
            name = name == null || name.isBlank() ? value : name;
        }

        public ObjectNode toJson(ObjectMapper mapper) {
            ObjectNode node = mapper.createObjectNode();
            node.put("value", value);
            node.put("name", name);
            if (description != null && !description.isBlank()) {
                node.put("description", description);
            }
            return node;
        }
    }

    public record ConfigOption(
            String id,
            String name,
            String description,
            String category,
            String type,
            String currentValue,
            List<ConfigOptionValue> options) {

        public ConfigOption {
            Objects.requireNonNull(id, "id");
            name = name == null || name.isBlank() ? id : name;
            type = type == null || type.isBlank() ? "select" : type;
            options = options == null ? List.of() : List.copyOf(options);
        }

        public ObjectNode toJson(ObjectMapper mapper) {
            ObjectNode node = mapper.createObjectNode();
            node.put("id", id);
            node.put("name", name);
            if (description != null && !description.isBlank()) {
                node.put("description", description);
            }
            if (category != null && !category.isBlank()) {
                node.put("category", category);
            }
            node.put("type", type);
            if (currentValue != null) {
                node.put("currentValue", currentValue);
            }
            ArrayNode arr = node.putArray("options");
            for (ConfigOptionValue opt : options) {
                arr.add(opt.toJson(mapper));
            }
            return node;
        }

        public static List<ConfigOption> listFromJson(JsonNode array) {
            if (array == null || !array.isArray()) return List.of();
            List<ConfigOption> result = new ArrayList<>();
            for (JsonNode item : array) {
                String id = item.path("id").asText("");
                if (id.isBlank()) continue;
                List<ConfigOptionValue> values = new ArrayList<>();
                JsonNode opts = item.path("options");
                if (opts.isArray()) {
                    for (JsonNode opt : opts) {
                        if (opt.has("options") && opt.get("options").isArray()) {
                            for (JsonNode grouped : opt.get("options")) {
                                String v = grouped.path("value").asText("");
                                if (!v.isBlank()) {
                                    values.add(new ConfigOptionValue(v, grouped.path("name").asText(v),
                                            grouped.path("description").asText(null)));
                                }
                            }
                        } else {
                            String v = opt.path("value").asText("");
                            if (!v.isBlank()) {
                                values.add(new ConfigOptionValue(v, opt.path("name").asText(v),
                                        opt.path("description").asText(null)));
                            }
                        }
                    }
                }
                result.add(new ConfigOption(
                        id,
                        item.path("name").asText(id),
                        item.path("description").asText(null),
                        item.path("category").asText(null),
                        item.path("type").asText("select"),
                        item.path("currentValue").asText(null),
                        values));
            }
            return List.copyOf(result);
        }
    }

    public record SessionInfo(String sessionId, String cwd, String title, String updatedAt) {
        public SessionInfo {
            Objects.requireNonNull(sessionId, "sessionId");
            cwd = cwd == null ? "" : cwd;
        }

        public ObjectNode toJson(ObjectMapper mapper) {
            ObjectNode node = mapper.createObjectNode();
            node.put("sessionId", sessionId);
            node.put("cwd", cwd);
            if (title != null && !title.isBlank()) {
                node.put("title", title);
            }
            if (updatedAt != null && !updatedAt.isBlank()) {
                node.put("updatedAt", updatedAt);
            }
            return node;
        }

        public static SessionInfo fromJson(JsonNode node) {
            if (node == null || !node.isObject()) return null;
            String id = node.path("sessionId").asText("");
            if (id.isBlank()) return null;
            return new SessionInfo(
                    id,
                    node.path("cwd").asText(""),
                    node.path("title").asText(null),
                    node.path("updatedAt").asText(null));
        }
    }

    public record AvailableCommand(String name, String description, String inputHint) {
        public AvailableCommand {
            Objects.requireNonNull(name, "name");
            description = description == null ? "" : description;
        }

        public ObjectNode toJson(ObjectMapper mapper) {
            ObjectNode node = mapper.createObjectNode();
            node.put("name", name);
            node.put("description", description);
            if (inputHint != null && !inputHint.isBlank()) {
                node.putObject("input").put("hint", inputHint);
            }
            return node;
        }

        public static List<AvailableCommand> listFromJson(JsonNode array) {
            if (array == null || !array.isArray()) return List.of();
            List<AvailableCommand> out = new ArrayList<>();
            for (JsonNode item : array) {
                String name = item.path("name").asText("");
                if (name.isBlank()) continue;
                String desc = item.path("description").asText("");
                String hint = item.path("input").path("hint").asText(null);
                out.add(new AvailableCommand(name, desc, hint));
            }
            return List.copyOf(out);
        }
    }

    public record PlanEntry(String content, String priority, String status) {
        public PlanEntry {
            content = content == null ? "" : content;
            priority = priority == null || priority.isBlank() ? "medium" : priority;
            status = status == null || status.isBlank() ? "pending" : status;
        }

        public ObjectNode toJson(ObjectMapper mapper) {
            ObjectNode node = mapper.createObjectNode();
            node.put("content", content);
            node.put("priority", priority);
            node.put("status", status);
            return node;
        }

        public static List<PlanEntry> listFromJson(JsonNode array) {
            if (array == null || !array.isArray()) return List.of();
            List<PlanEntry> out = new ArrayList<>();
            for (JsonNode item : array) {
                out.add(new PlanEntry(
                        item.path("content").asText(""),
                        item.path("priority").asText("medium"),
                        item.path("status").asText("pending")));
            }
            return List.copyOf(out);
        }
    }

    public record PermissionOption(String optionId, String name, String kind) {
        public PermissionOption {
            Objects.requireNonNull(optionId, "optionId");
            name = name == null || name.isBlank() ? optionId : name;
            kind = kind == null || kind.isBlank() ? PERM_ALLOW_ONCE : kind;
        }

        public ObjectNode toJson(ObjectMapper mapper) {
            ObjectNode node = mapper.createObjectNode();
            node.put("optionId", optionId);
            node.put("name", name);
            node.put("kind", kind);
            return node;
        }

        public static List<PermissionOption> listFromJson(JsonNode array) {
            if (array == null || !array.isArray()) return List.of();
            List<PermissionOption> out = new ArrayList<>();
            for (JsonNode item : array) {
                String id = item.path("optionId").asText("");
                if (id.isBlank()) continue;
                out.add(new PermissionOption(id, item.path("name").asText(id), item.path("kind").asText(PERM_ALLOW_ONCE)));
            }
            return List.copyOf(out);
        }
    }

    public record McpServerConfig(
            String name,
            String transportType,
            String command,
            List<String> args,
            Map<String, String> env,
            String url,
            Map<String, String> headers) {

        public McpServerConfig {
            Objects.requireNonNull(name, "name");
            args = args == null ? List.of() : List.copyOf(args);
            env = env == null ? Map.of() : Map.copyOf(env);
            headers = headers == null ? Map.of() : Map.copyOf(headers);
        }

        public static McpServerConfig stdio(String name, String command, List<String> args, Map<String, String> env) {
            return new McpServerConfig(name, "stdio", Objects.requireNonNull(command, "command"),
                    args, env, null, Map.of());
        }

        public static McpServerConfig http(String name, String url, Map<String, String> headers) {
            return new McpServerConfig(name, "http", null, List.of(), Map.of(),
                    Objects.requireNonNull(url, "url"), headers);
        }

        public static McpServerConfig sse(String name, String url, Map<String, String> headers) {
            return new McpServerConfig(name, "sse", null, List.of(), Map.of(),
                    Objects.requireNonNull(url, "url"), headers);
        }

        public boolean isRemote() {
            return url != null && !url.isBlank();
        }

        public ObjectNode toJson(ObjectMapper mapper, AgentCapabilities capabilities) {
            ObjectNode entry = mapper.createObjectNode();
            entry.put("name", name);
            if (isRemote()) {
                String type = transportType;
                if ("http".equalsIgnoreCase(type) && !capabilities.mcpHttp() && capabilities.mcpSse()) {
                    type = "sse";
                } else if ("sse".equalsIgnoreCase(type) && !capabilities.mcpSse() && capabilities.mcpHttp()) {
                    type = "http";
                } else if (type == null || type.isBlank()) {
                    type = capabilities.mcpHttp() ? "http" : (capabilities.mcpSse() ? "sse" : null);
                }
                if (type == null || ("http".equalsIgnoreCase(type) && !capabilities.mcpHttp())
                        || ("sse".equalsIgnoreCase(type) && !capabilities.mcpSse())) {
                    return null;
                }
                entry.put("type", type);
                entry.put("url", url);
                ArrayNode hdrs = entry.putArray("headers");
                for (Map.Entry<String, String> h : headers.entrySet()) {
                    ObjectNode pair = hdrs.addObject();
                    pair.put("name", h.getKey());
                    pair.put("value", h.getValue());
                }
            } else {
                entry.put("command", command);
                ArrayNode arr = entry.putArray("args");
                args.forEach(arr::add);
                ArrayNode envArr = entry.putArray("env");
                for (Map.Entry<String, String> e : env.entrySet()) {
                    ObjectNode pair = envArr.addObject();
                    pair.put("name", e.getKey());
                    pair.put("value", e.getValue());
                }
            }
            return entry;
        }

        public static List<McpServerConfig> listFromJson(JsonNode array) {
            if (array == null || !array.isArray()) return List.of();
            List<McpServerConfig> out = new ArrayList<>();
            for (JsonNode item : array) {
                if (!item.isObject()) continue;
                String name = item.path("name").asText("");
                if (name.isBlank()) continue;
                String type = item.path("type").asText("");
                String url = item.path("url").asText("");
                if (!url.isBlank() || "http".equalsIgnoreCase(type) || "sse".equalsIgnoreCase(type)) {
                    Map<String, String> headers = parseNameValuePairs(item.path("headers"));
                    String resolvedType = "sse".equalsIgnoreCase(type) ? "sse" : "http";
                    if (!url.isBlank()) {
                        out.add(new McpServerConfig(name, resolvedType, null, List.of(), Map.of(), url, headers));
                    }
                } else {
                    String cmd = item.path("command").asText("");
                    if (cmd.isBlank()) continue;
                    List<String> args = new ArrayList<>();
                    JsonNode argsNode = item.path("args");
                    if (argsNode.isArray()) {
                        for (JsonNode a : argsNode) {
                            args.add(a.asText(""));
                        }
                    }
                    Map<String, String> env = parseNameValuePairs(item.path("env"));
                    out.add(stdio(name, cmd, args, env));
                }
            }
            return List.copyOf(out);
        }

        private static Map<String, String> parseNameValuePairs(JsonNode node) {
            Map<String, String> map = new LinkedHashMap<>();
            if (node == null || node.isMissingNode() || node.isNull()) return map;
            if (node.isArray()) {
                for (JsonNode pair : node) {
                    String k = pair.path("name").asText("");
                    if (!k.isBlank()) map.put(k, pair.path("value").asText(""));
                }
            } else if (node.isObject()) {
                node.fields().forEachRemaining(e -> map.put(e.getKey(), e.getValue().asText("")));
            }
            return map;
        }
    }

    public static String mapToolKind(String toolName) {
        if (toolName == null || toolName.isBlank()) return TOOL_KIND_OTHER;
        String lower = toolName.trim().toLowerCase(Locale.ROOT);
        if (lower.equals("read") || lower.equals("read_batch") || lower.equals("read_file")
                || lower.equals("file_context") || lower.equals("list") || lower.equals("todoread")
                || lower.equals("fetch_result") || lower.equals("fetch_result_batch")
                || lower.equals("process_log")) {
            return TOOL_KIND_READ;
        }
        if (lower.equals("edit") || lower.equals("edit_batch") || lower.equals("edit_patch")
                || lower.equals("write") || lower.equals("patch") || lower.equals("draft")
                || lower.equals("draft_batch") || lower.equals("edit_file") || lower.equals("write_file")) {
            return TOOL_KIND_EDIT;
        }
        if (lower.equals("grep") || lower.equals("grep_batch") || lower.equals("glob")
                || lower.equals("code_search") || lower.equals("knowledge_search")
                || lower.equals("rag_search") || lower.equals("transcript_search")
                || lower.equals("graph_search") || lower.equals("websearch") || lower.equals("explore")) {
            return TOOL_KIND_SEARCH;
        }
        if (lower.equals("bash") || lower.equals("process") || lower.equals("build")
                || lower.equals("script") || lower.equals("run_command")) {
            return TOOL_KIND_EXECUTE;
        }
        if (lower.equals("webfetch") || lower.equals("browser") || lower.equals("crawl_source")
                || lower.equals("crawl_documents")) {
            return TOOL_KIND_FETCH;
        }
        if (lower.equals("todowrite") || lower.equals("todo_apply_batch")
                || lower.equals("graph_reason") || lower.equals("ask_graph_verify")) {
            return TOOL_KIND_THINK;
        }
        if (lower.equals("exit_plan_mode")) {
            return TOOL_KIND_SWITCH_MODE;
        }
        return TOOL_KIND_OTHER;
    }
}
