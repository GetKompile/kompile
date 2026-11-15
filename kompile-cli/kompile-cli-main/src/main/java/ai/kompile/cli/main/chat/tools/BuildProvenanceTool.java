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
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Build provenance ledger: what was built, against which commit, in which session, with
 * which outputs, and why. Records are stored per project under
 * {@code .kompile/build-provenance/} — the {@code build} tool writes one automatically for
 * every sanctioned run; this tool lists, reads, and records manual entries (e.g. builds
 * performed by the user or by an external process the agent wants on the record).
 *
 * <p>Actions: {@code record}, {@code list}, {@code get}, {@code latest}.</p>
 */
public final class BuildProvenanceTool implements CliTool {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    @Override
    public String id() {
        return "build_provenance";
    }

    @Override
    public String description() {
        return "Record and browse build provenance: commit hash, session id, associated outputs, "
                + "and a description for every build. The `build` tool records automatically; "
                + "use this tool to list past builds (list), read one (get), take the newest "
                + "(latest), or put a manual build on the record (record, e.g. one run by the "
                + "user or an external process). Stored under .kompile/build-provenance/.\n\n"
                + "Actions: record | list | get | latest";
    }

    @Override
    public String compactHint() {
        return "build_provenance: build ledger — {\"action\": \"record|list|get|latest\"}; record needs "
                + "description (commit auto-detected from git HEAD); list filters by commit/session_id prefix.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        addStringProp(props, "action", "Action: record | list | get | latest");
        addStringProp(props, "description",
                "What the build does and why (required for record)");
        addStringProp(props, "command",
                "The build command, e.g. 'mvn -pl :module install' (optional for record)");
        addStringProp(props, "build_tool",
                "Build tool head, e.g. 'mvn' (auto-derived from command if omitted)");
        addStringProp(props, "commit",
                "Commit hash the build ran against (auto-detected from git HEAD if omitted; "
                        + "prefix-matches on list)");
        addStringProp(props, "session_id",
                "Session id to attribute (defaults to this session; filters on list)");
        addStringProp(props, "outputs",
                "Associated outputs: artifact paths, log locations, or result references — "
                        + "comma or newline separated");
        addStringProp(props, "id", "Record id for get");
        addIntProp(props, "limit", "Max records for list (default 20)");
        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public String permissionKey() {
        return "build_provenance";
    }

    @Override
    public McpToolAnnotations mcpAnnotations() {
        return McpToolAnnotations.WRITE;
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        context.checkPermission(permissionKey(), "build provenance tracking");

        String action = params.path("action").asText("");
        Path root = TestCaptureConfig.root(context.getWorkingDirectory());
        try {
            return switch (action) {
                case "record" -> doRecord(params, root, context);
                case "list" -> doList(params, root);
                case "get" -> doGet(params, root);
                case "latest" -> doLatest(root);
                default -> ToolResult.error("Unknown action: " + action + ". Actions: record | list | get | latest");
            };
        } catch (IOException e) {
            return ToolResult.error("Build provenance store error: " + e.getMessage());
        } catch (IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }
    }

    private ToolResult doRecord(JsonNode params, Path root, ToolContext context) throws IOException {
        String description = params.path("description").asText("").trim();
        if (description.isEmpty()) {
            return ToolResult.error("description is required for action=record");
        }
        String command = params.path("command").asText("").trim();
        String buildTool = params.path("build_tool").asText("").trim();
        if (buildTool.isEmpty() && !command.isEmpty()) {
            buildTool = BuildTool.buildHead(command);
        }

        Map<String, Object> revision = BuildProvenanceStore.revision(root);
        String commit = params.path("commit").asText("").trim();
        if (commit.isEmpty() && revision.get("commit") != null) {
            commit = String.valueOf(revision.get("commit"));
        }

        Map<String, Object> record = new LinkedHashMap<>();
        record.put("id", BuildProvenanceStore.newId());
        record.put("timestamp", Instant.now().toString());
        record.put("description", description);
        record.put("sessionId", params.path("session_id").asText("").trim().isEmpty()
                ? context.getSessionId()
                : params.path("session_id").asText().trim());
        if (!command.isEmpty()) {
            record.put("command", command);
        }
        if (!buildTool.isEmpty()) {
            record.put("buildTool", buildTool);
        }
        if (!commit.isEmpty()) {
            record.put("commit", commit);
            record.put("commitShort", commit.length() > 7 ? commit.substring(0, 7) : commit);
        }
        String branch = params.path("branch").asText("").trim();
        if (branch.isEmpty() && revision.get("branch") != null) {
            branch = String.valueOf(revision.get("branch"));
        }
        if (!branch.isEmpty()) {
            record.put("branch", branch);
        }
        List<String> outputs = parseOutputs(params.path("outputs").asText(""));
        if (!outputs.isEmpty()) {
            record.put("outputs", outputs);
        }
        record.put("source", "manual");

        Path saved = BuildProvenanceStore.save(root, record);
        return ToolResult.success("Build provenance recorded",
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(record),
                Map.of("id", record.get("id"), "path", saved.toString()));
    }

    private ToolResult doList(JsonNode params, Path root) throws IOException {
        List<Map<String, Object>> records = BuildProvenanceStore.loadAll(root);
        String commitFilter = params.path("commit").asText("").trim().toLowerCase(java.util.Locale.ROOT);
        String sessionFilter = params.path("session_id").asText("").trim();
        int limit = Math.max(1, params.path("limit").asInt(20));

        List<Map<String, Object>> filtered = new ArrayList<>();
        for (Map<String, Object> record : records) {
            if (!commitFilter.isEmpty() && !String.valueOf(record.getOrDefault("commit", ""))
                    .toLowerCase(java.util.Locale.ROOT).startsWith(commitFilter)) {
                continue;
            }
            if (!sessionFilter.isEmpty() && !sessionFilter.equals(record.get("sessionId"))) {
                continue;
            }
            filtered.add(record);
            if (filtered.size() >= limit) {
                break;
            }
        }

        StringBuilder sb = new StringBuilder()
                .append(records.size()).append(" record(s) total, showing ").append(filtered.size())
                .append(" (newest first):\n");
        for (Map<String, Object> record : filtered) {
            sb.append(record.get("id"))
                    .append("  ").append(record.get("timestamp"))
                    .append("  ").append(record.getOrDefault("buildTool", "?"))
                    .append("  commit=").append(record.getOrDefault("commitShort", record.getOrDefault("commit", "none")))
                    .append("  session=").append(record.getOrDefault("sessionId", "unknown"))
                    .append("  ").append(record.getOrDefault("description", ""))
                    .append('\n');
        }
        return ToolResult.success("Build provenance list", sb.toString(),
                Map.of("total", records.size(), "shown", filtered.size()));
    }

    private ToolResult doGet(JsonNode params, Path root) throws IOException {
        String id = params.path("id").asText("").trim();
        if (id.isEmpty()) {
            return ToolResult.error("id is required for action=get");
        }
        Map<String, Object> record = BuildProvenanceStore.get(root, id).orElse(null);
        if (record == null) {
            return ToolResult.error("No build provenance record with id '" + id
                    + "'. Use action=list to see stored ids.");
        }
        return ToolResult.success("Build provenance " + id,
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(record), Map.of("id", id));
    }

    private ToolResult doLatest(Path root) throws IOException {
        List<Map<String, Object>> records = BuildProvenanceStore.loadAll(root);
        if (records.isEmpty()) {
            return ToolResult.error("No build provenance records yet — run the `build` tool "
                    + "or record one manually with action=record.");
        }
        Map<String, Object> record = records.get(0);
        return ToolResult.success("Latest build provenance",
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(record),
                Map.of("id", String.valueOf(record.get("id"))));
    }

    private static List<String> parseOutputs(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.stream(raw.split("[,\n]"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private static void addStringProp(ObjectNode props, String name, String description) {
        props.putObject(name).put("type", "string").put("description", description);
    }

    private static void addIntProp(ObjectNode props, String name, String description) {
        props.putObject(name).put("type", "integer").put("description", description);
    }
}
