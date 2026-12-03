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

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Run MULTIPLE {@code draft} operations in ONE tool call — apply several drafts, show/log a set of
 * drafts, list + audit, revise several drafts, and so on. Each {@code operations[]} entry takes exactly
 * the parameters of {@code draft} and is executed by one shared {@link DraftTool}, so every operation
 * keeps its own semantics: each apply is still all-or-nothing, drift- and lock-checked, audited and
 * recorded in the diff index. Operations run in order; results come back as one section per
 * operation, and a failing operation does not block the rest unless {@code stop_on_error} is set.
 */
public class DraftBatchTool implements CliTool {

    static final int MAX_OPERATIONS = 20;

    /** Top-level parameters copied into every operation that does not set them itself. */
    private static final List<String> INHERITED = List.of("model", "agent_name");

    private final DraftTool draft;

    public DraftBatchTool() {
        this(null);
    }

    public DraftBatchTool(CoordinationStateManager coordinationManager) {
        this.draft = new DraftTool(coordinationManager);
    }

    @Override
    public String id() { return "draft_batch"; }

    @Override
    public String description() {
        return "Run MULTIPLE draft operations in a single call — use this instead of several sequential "
                + "draft calls (e.g. apply a set of drafts, show or log several drafts, list + audit, revise "
                + "several drafts). Each operations[] entry takes the same parameters as draft: action "
                + "(create, revise, show, log, list, rebase, apply, revert, discard, supersede, audit), draft_id, "
                + "supersede_with, "
                + "revision, apply_id, title, note, files/edits/patches, drop_paths, status, session_id. "
                + "Top-level model and agent_name apply to every operation that does not set its own. "
                + "Operations run in order; each keeps draft's guarantees (apply is all or nothing and "
                + "refuses drifted or locked files). Results are one section per operation; a failing "
                + "operation does not block the rest unless stop_on_error=true, which skips the remaining "
                + "operations after the first failure.";
    }

    @Override
    public String compactHint() {
        return "MANY draft ops in ONE call: operations=[{action,draft_id?,revision?,apply_id?,...}] — same "
                + "params as draft; top-level model/agent_name inherited. Per-op sections; failures don't "
                + "block the rest unless stop_on_error=true.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectMapper om = JsonUtils.standardMapper();
        ObjectNode schema = om.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");

        ObjectNode operations = props.putObject("operations");
        operations.put("type", "array");
        operations.put("description", "draft operations to run, in order (max " + MAX_OPERATIONS
                + "); each entry takes the same parameters as the draft tool");
        ObjectNode item = operations.putObject("items");
        item.put("type", "object");
        // The entry schema IS the draft tool's schema, so the two can never drift apart.
        item.set("properties", draft.parameterSchema().path("properties").deepCopy());
        item.putArray("required").add("action");

        props.putObject("model").put("type", "string").put("description",
                "Your model id, used by every operation that does not pass its own model");
        EditCoordinatorTool.addEditAgentNameProperty(props);
        props.putObject("stop_on_error").put("type", "boolean").put("description",
                "Skip the remaining operations after the first failure (default false)");

        schema.putArray("required").add("operations");
        return schema;
    }

    @Override
    public String permissionKey() { return draft.permissionKey(); }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        JsonNode operations = params.path("operations");
        if (!operations.isArray() || operations.isEmpty()) {
            return ToolResult.error("operations (non-empty array) is required");
        }
        if (operations.size() > MAX_OPERATIONS) {
            return ToolResult.error("operations has " + operations.size() + " entries (max " + MAX_OPERATIONS
                    + ") — split into several draft_batch calls");
        }
        boolean stopOnError = params.path("stop_on_error").asBoolean(false);

        StringBuilder out = new StringBuilder();
        List<Map<String, Object>> results = new ArrayList<>();
        int succeeded = 0;
        int failed = 0;
        int skipped = 0;
        int index = 0;
        for (JsonNode operation : operations) {
            index++;
            String label = "[" + index + "] " + label(operation);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("index", index);
            entry.put("action", operation.path("action").asText(""));
            if (stopOnError && failed > 0) {
                skipped++;
                entry.put("status", "skipped");
                results.add(entry);
                out.append("== ").append(label).append(" — SKIPPED (stop_on_error after an earlier failure)\n\n");
                continue;
            }
            String error = null;
            ToolResult result = null;
            if (!operation.isObject()) {
                error = "each operation must be an object with an action";
            } else {
                try {
                    result = draft.execute(withDefaults(operation, params), context);
                    if (result.isError()) error = result.getOutput();
                } catch (ToolExecutionException | RuntimeException e) {
                    error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                }
            }
            if (error != null) {
                failed++;
                entry.put("status", "error");
                entry.put("error", firstLine(error));
                out.append("== ").append(label).append(" — ERROR: ").append(error.stripTrailing()).append("\n\n");
            } else {
                succeeded++;
                entry.put("status", "ok");
                if (result.getMetadata() != null) entry.putAll(result.getMetadata());
                String body = result.getOutput();
                out.append("== ").append(label).append('\n')
                        .append(body == null || body.isBlank() ? "(no output)" : body.stripTrailing())
                        .append("\n\n");
            }
            results.add(entry);
        }

        String summary = succeeded + "/" + operations.size() + " operations succeeded"
                + (failed > 0 ? ", " + failed + " failed" : "")
                + (skipped > 0 ? ", " + skipped + " skipped" : "");
        String output = summary + "\n\n" + out.toString().stripTrailing();
        if (succeeded == 0) {
            return ToolResult.error(output);
        }
        return ToolResult.success("draft_batch", output,
                Map.of("operations", operations.size(), "succeeded", succeeded, "failed", failed,
                        "skipped", skipped, "results", results));
    }

    /** The operation with the batch's top-level model/agent_name filled in where it sets none. */
    private static JsonNode withDefaults(JsonNode operation, JsonNode params) {
        ObjectNode merged = ((ObjectNode) operation).deepCopy();
        for (String key : INHERITED) {
            String inherited = params.path(key).asText("").strip();
            if (!inherited.isEmpty() && merged.path(key).asText("").isBlank()) {
                merged.put(key, inherited);
            }
        }
        return merged;
    }

    private static String label(JsonNode operation) {
        StringBuilder label = new StringBuilder(operation.path("action").asText("(no action)"));
        for (String key : List.of("draft_id", "apply_id", "revision", "title")) {
            String value = operation.path(key).asText("");
            if (!value.isBlank()) label.append(' ').append(key).append('=').append(value);
        }
        return label.toString();
    }

    private static String firstLine(String text) {
        return text == null ? "" : text.lines().findFirst().orElse("");
    }
}
