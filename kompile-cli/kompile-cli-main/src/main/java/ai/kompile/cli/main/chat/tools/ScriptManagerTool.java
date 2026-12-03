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
import ai.kompile.cli.main.chat.scripts.ScriptConfig;
import ai.kompile.cli.main.chat.scripts.ScriptRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Manage reusable script components (the {@code script} tool's registry). Scripts live
 * under kompile configuration — {@code ~/.kompile/scripts/<name>/} (user scope) or
 * {@code <project>/.kompile/scripts/<name>/} (project scope) — decoupled from source
 * repositories, like skills. Create/update/delete manage the manifest and source file;
 * {@code script} runs a registered script.
 *
 * <p>This is the sanctioned answer to the script enforcer's blanket interpreter ban:
 * instead of one-off {@code python3 -c …} / {@code node -e …} shell work, register the
 * script here and run it by name.</p>
 */
public final class ScriptManagerTool implements CliTool {

    private static final ObjectMapper OM = JsonUtils.standardMapper();

    @Override
    public String id() { return "script_manager"; }

    @Override
    public String description() {
        return "Manage registered script components (kompile configuration, like skills). "
                + "Actions: list_scripts, get_script, create_script, update_script, delete_script. "
                + "Each script declares a supported interpreter (bash|sh|python|python3|node|perl|ruby|php|lua|Rscript|julia|java), "
                + "a description, and an optional timeout; the source is stored in ~/.kompile/scripts/<name>/ (user scope, create default) "
                + "or <project>/.kompile/scripts/<name>/ (project_scope=true). Run registered scripts with the `script` tool — "
                + "shell interpreters are banned by the script enforcer, so reusable work MUST go through here. "
                + "Pure verification scripts can declare cache_results=true so identical green runs "
                + "(same args, unchanged file inputs, within TTL) answer from the verification cache.";
    }

    @Override
    public String compactHint() {
        return "script_manager: list_scripts|get_script|create_script|update_script|delete_script; "
                + "create needs name/description/interpreter/content; scripts live in ~/.kompile/scripts (user) or .kompile/scripts (project).";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = OM.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        ObjectNode action = props.putObject("action");
        action.put("type", "string");
        action.put("description", "Operation: list_scripts|get_script|create_script|update_script|delete_script");
        action.putArray("enum").add("list_scripts").add("get_script").add("create_script")
                .add("update_script").add("delete_script");
        props.putObject("name").put("type", "string")
                .put("description", "Script name ([A-Za-z][A-Za-z0-9_-]*); required for get/update/delete/create");
        props.putObject("description").put("type", "string")
                .put("description", "What the script does; required on create so other agents can discover it");
        ObjectNode interpreter = props.putObject("interpreter");
        interpreter.put("type", "string");
        interpreter.put("description", "One of: " + String.join("|", ScriptRegistry.SUPPORTED_INTERPRETERS));
        props.putObject("content").put("type", "string")
                .put("description", "Full script source; required on create, optional on update");
        props.putObject("timeout_seconds").put("type", "integer")
                .put("description", "Default run timeout (seconds); default 120");
        props.putObject("project_scope").put("type", "boolean")
                .put("description", "true stores in <project>/.kompile/scripts; default stores in ~/.kompile/scripts (create only)");
        props.putObject("cache_results").put("type", "boolean")
                .put("description", "Mark this script as a PURE verification check whose green runs may be "
                        + "served from the verification cache (same source, args, unchanged file inputs, within TTL). "
                        + "Only for checks with no side effects — never builds, benchmarks, or anything that mutates state.");
        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public String permissionKey() { return "script_manager"; }

    @Override
    public McpToolAnnotations mcpAnnotations() { return McpToolAnnotations.WRITE; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        context.checkPermission(permissionKey(), "Manage registered scripts");
        String action = params.path("action").asText("");
        ScriptRegistry registry = new ScriptRegistry(context.getWorkingDirectory());
        try {
            return switch (action) {
                case "list_scripts" -> listScripts(registry);
                case "get_script" -> getScript(params, registry);
                case "create_script" -> createScript(params, registry);
                case "update_script" -> updateScript(params, registry);
                case "delete_script" -> deleteScript(params, registry);
                default -> ToolResult.error("Unknown action: " + action
                        + ". Valid actions: list_scripts, get_script, create_script, update_script, delete_script");
            };
        } catch (IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        } catch (Exception e) {
            return ToolResult.error("script_manager failed: " + e.getMessage());
        }
    }

    private ToolResult listScripts(ScriptRegistry registry) {
        List<ScriptRegistry.ScriptRef> scripts = registry.list();
        if (scripts.isEmpty()) {
            return ToolResult.success("script_manager: list_scripts",
                    "No registered scripts. Create one with create_script (name, description, interpreter, content).",
                    Map.of("total", 0));
        }
        StringBuilder sb = new StringBuilder();
        for (ScriptRegistry.ScriptRef ref : scripts) {
            ScriptConfig config = ref.config();
            sb.append(ref.projectScope() ? "[project] " : "[user]    ")
                    .append(config.name())
                    .append(" — ").append(config.interpreter())
                    .append(" (timeout ").append(config.effectiveTimeoutSeconds()).append("s)\n")
                    .append("    ").append(config.description()).append('\n');
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("total", scripts.size());
        metadata.put("names", scripts.stream().map(ref -> ref.config().name()).toList());
        return ToolResult.success("script_manager: list_scripts (" + scripts.size() + ")", sb.toString(), metadata);
    }

    private ToolResult getScript(JsonNode params, ScriptRegistry registry) {
        String name = params.path("name").asText("").trim();
        ScriptRegistry.ScriptRef ref = registry.resolve(name).orElse(null);
        if (ref == null) {
            return ToolResult.error("No registered script named '" + name + "'. Use list_scripts.");
        }
        try {
            String content = java.nio.file.Files.readString(ref.scriptFile());
            ObjectNode data = OM.createObjectNode();
            data.put("name", ref.config().name());
            data.put("description", ref.config().description());
            data.put("interpreter", ref.config().interpreter());
            data.put("timeoutSeconds", ref.config().effectiveTimeoutSeconds());
            data.put("projectScope", ref.projectScope());
            data.put("content", content);
            return ToolResult.success("script_manager: get_script " + name,
                    "[" + (ref.projectScope() ? "project" : "user") + "] " + ref.config().name()
                            + " (" + ref.config().interpreter() + ")\n" + ref.config().description()
                            + "\n\n" + content,
                    Map.of("script", data));
        } catch (Exception e) {
            return ToolResult.error("Could not read script '" + name + "': " + e.getMessage());
        }
    }

    private ToolResult createScript(JsonNode params, ScriptRegistry registry) {
        String name = params.path("name").asText("").trim();
        String description = params.path("description").asText("").trim();
        String interpreter = params.path("interpreter").asText("").trim();
        String content = params.path("content").asText("");
        if (name.isEmpty() || interpreter.isEmpty()) {
            return ToolResult.error("create_script requires name, description, interpreter and content");
        }
        if (content.isBlank()) {
            return ToolResult.error("content is required: the full script source");
        }
        if (registry.resolve(name).isPresent()) {
            return ToolResult.error("A script named '" + name + "' already exists — use update_script.");
        }
        ScriptConfig config = new ScriptConfig(name, description, interpreter,
                params.has("timeout_seconds") && params.path("timeout_seconds").isInt()
                        ? params.path("timeout_seconds").asInt() : null,
                params.has("cache_results") && params.path("cache_results").isBoolean()
                        ? params.path("cache_results").asBoolean() : null);
        try {
            ScriptRegistry.ScriptRef ref = registry.create(config, content, params.path("project_scope").asBoolean(false));
            return ToolResult.success("script_manager: created " + name,
                    "Registered [" + (ref.projectScope() ? "project" : "user") + "] script '" + name
                            + "' (" + interpreter + "). Run it with the script tool: {\"name\": \"" + name + "\"}",
                    Map.of("name", name, "interpreter", interpreter,
                            "projectScope", ref.projectScope()));
        } catch (IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        } catch (Exception e) {
            return ToolResult.error("Could not create script: " + e.getMessage());
        }
    }

    private ToolResult updateScript(JsonNode params, ScriptRegistry registry) {
        String name = params.path("name").asText("").trim();
        if (name.isEmpty()) {
            return ToolResult.error("update_script requires name");
        }
        ScriptConfig patch = new ScriptConfig(name,
                params.path("description").asText(""),
                params.path("interpreter").asText(""),
                params.has("timeout_seconds") && params.path("timeout_seconds").isInt()
                        ? params.path("timeout_seconds").asInt() : null,
                params.has("cache_results") && params.path("cache_results").isBoolean()
                        ? params.path("cache_results").asBoolean() : null);
        String content = params.has("content") && !params.path("content").isNull()
                ? params.path("content").asText("") : null;
        try {
            ScriptRegistry.ScriptRef ref = registry.update(name,
                    new ScriptConfig(name, blankToNull(patch.description()), blankToNull(patch.interpreter()), patch.timeoutSeconds()),
                    content == null || content.isEmpty() ? null : content);
            if (ref == null) {
                return ToolResult.error("No registered script named '" + name + "'. Use create_script.");
            }
            return ToolResult.success("script_manager: updated " + name,
                    "Updated [" + (ref.projectScope() ? "project" : "user") + "] script '" + name
                            + "' (" + ref.config().interpreter() + ")",
                    Map.of("name", name));
        } catch (IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        } catch (Exception e) {
            return ToolResult.error("Could not update script: " + e.getMessage());
        }
    }

    private ToolResult deleteScript(JsonNode params, ScriptRegistry registry) {
        String name = params.path("name").asText("").trim();
        if (name.isEmpty()) {
            return ToolResult.error("delete_script requires name");
        }
        try {
            if (!registry.delete(name)) {
                return ToolResult.error("No registered script named '" + name + "'.");
            }
            return ToolResult.success("script_manager: deleted " + name,
                    "Deleted registered script '" + name + "'", Map.of("name", name));
        } catch (Exception e) {
            return ToolResult.error("Could not delete script: " + e.getMessage());
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
