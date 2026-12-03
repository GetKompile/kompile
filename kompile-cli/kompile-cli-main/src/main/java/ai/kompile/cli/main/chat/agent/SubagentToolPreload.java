/*
 *   Copyright 2025 Kompile Inc.
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.main.chat.config.SubagentHarnessConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Which Kompile tools a worker has loaded from its first request.
 *
 * <p>A worker sees Kompile's tools only, never a vendor runtime's own. Of those, the
 * preloaded ones arrive with their full schemas; every other tool stays behind the route's
 * tool loader (Claude Code's ToolSearch, Kompile's {@code activate_tools}) and costs nothing
 * until the worker loads it. The dispatcher picks the set per task ({@code preload_tools});
 * a dispatch that names none gets the configured default, set with
 * {@code /subagent-config preload-tools a,b,c} and stored as {@value #CONFIG_KEY} in
 * {@code ~/.kompile/config/subagent-config.json}.</p>
 *
 * <p>{@value #REPORT_TOOL} is always in the set: the exit gate and the budget checkpoint ask
 * the worker to post its report with it, so it must never need loading first.</p>
 */
public final class SubagentToolPreload {

    public static final String CONFIG_KEY = "defaultPreloadTools";
    public static final String REPORT_TOOL = "progress";
    /** The default when nothing is configured: reading, searching and editing, plus the report. */
    public static final List<String> DEFAULT_TOOLS = List.of("read", "grep", "glob", "edit", "write", REPORT_TOOL);

    private static final ObjectMapper JSON = new ObjectMapper();

    private SubagentToolPreload() { }

    /** The set a worker gets: the dispatcher's choice, else the configured default; always with the report tool. */
    public static List<String> resolve(List<String> dispatched) {
        return resolve(dispatched, configuredDefault());
    }

    public static List<String> resolve(List<String> dispatched, List<String> configuredDefault) {
        Set<String> tools = new LinkedHashSet<>(normalize(dispatched != null ? dispatched : configuredDefault));
        tools.add(REPORT_TOOL);
        return List.copyOf(tools);
    }

    /** The dispatch argument's schema description, shared by every dispatch tool. */
    public static final String ARGUMENT_DESCRIPTION =
            "Kompile tools this worker has loaded from its first request (bare ids, e.g. read, grep, edit, build). "
                    + "Choose them for this task: every other Kompile tool stays behind the tool loader and the worker "
                    + "loads it only if it needs it, so each preloaded tool's schema is paid on every request. "
                    + "Omit for the configured default (/subagent-config preload-tools); progress is always included. "
                    + "Workers never get a vendor runtime's own tools.";

    /** A dispatch argument: a JSON array of names or one comma-separated string; null when absent. */
    public static List<String> fromArgument(Object value) {
        if (value == null) return null;
        if (value instanceof Collection<?> list) {
            List<String> names = new ArrayList<>();
            for (Object item : list) if (item != null) names.add(item.toString());
            return normalize(names);
        }
        if (value instanceof JsonNode node) {
            if (node.isNull() || node.isMissingNode()) return null;
            if (node.isArray()) {
                List<String> names = new ArrayList<>();
                node.forEach(item -> names.add(item.asText("")));
                return normalize(names);
            }
            return parse(node.asText(""));
        }
        return parse(value.toString());
    }

    /** {@code a, b ,c} or a JSON-free list: trimmed, lower-cased, provider prefixes stripped, de-duplicated. */
    public static List<String> parse(String commaSeparated) {
        if (commaSeparated == null || commaSeparated.isBlank()) return List.of();
        return normalize(List.of(commaSeparated.split("[,\\s]+")));
    }

    static List<String> normalize(Collection<String> names) {
        Set<String> out = new LinkedHashSet<>();
        if (names == null) return List.of();
        for (String name : names) {
            String id = bareToolId(name);
            if (!id.isEmpty()) out.add(id);
        }
        return List.copyOf(out);
    }

    /**
     * {@code mcp__kompile__read} (Claude Code), {@code kompile_read} (OpenCode),
     * {@code mcp_kompile_read} (Antigravity) and {@code read} all name the tool {@code read}.
     */
    public static String bareToolId(String name) {
        if (name == null) return "";
        String id = name.strip().toLowerCase(Locale.ROOT);
        if (id.startsWith("mcp__")) {
            int sep = id.indexOf("__", 5);
            id = sep < 0 ? id.substring(5) : id.substring(sep + 2);
        } else if (id.startsWith(AGY_KOMPILE_PREFIX)) {
            id = id.substring(AGY_KOMPILE_PREFIX.length());
        } else if (id.startsWith("kompile_")) {
            id = id.substring("kompile_".length());
        }
        return id;
    }

    /** Antigravity declares a preloaded Kompile tool as {@code mcp_kompile_<tool>}. */
    static final String AGY_KOMPILE_PREFIX = "mcp_kompile_";
    /** Antigravity's loader for a lazy MCP tool: {@code {ServerName, ToolName, Arguments}}. */
    static final String AGY_MCP_LOADER = "call_mcp_tool";

    /**
     * The Kompile tool a provider-side call really ran, and its arguments: an Antigravity
     * {@code call_mcp_tool} on the kompile server is its {@code ToolName} with its
     * {@code Arguments}; anything else is itself. Null input stays null.
     */
    public static Call unwrap(String rawName, JsonNode input) {
        String bare = bareToolId(rawName);
        if (AGY_MCP_LOADER.equals(bare) && input != null && input.isObject()
                && "kompile".equalsIgnoreCase(input.path("ServerName").asText(""))) {
            JsonNode arguments = input.get("Arguments");
            return new Call(bareToolId(input.path("ToolName").asText("")), arguments);
        }
        return new Call(bare, input);
    }

    /** A provider-side tool call as Kompile names it. */
    public record Call(String tool, JsonNode arguments) { }

    public static List<String> configuredDefault() {
        return configuredDefault(SubagentHarnessConfig.path());
    }

    public static List<String> configuredDefault(Path path) {
        if (path == null || Files.notExists(path)) return DEFAULT_TOOLS;
        try {
            JsonNode root = JSON.readTree(path.toFile());
            JsonNode list = root == null ? null : root.get(CONFIG_KEY);
            if (list == null || !list.isArray()) return DEFAULT_TOOLS;
            List<String> names = new ArrayList<>();
            list.forEach(node -> names.add(node.asText("")));
            return normalize(names);
        } catch (IOException | RuntimeException unreadable) {
            return DEFAULT_TOOLS;
        }
    }

    /** Save the default; {@code null} removes the key so the built-in default applies again. Other keys are kept. */
    public static void saveDefault(Path path, List<String> tools) throws IOException {
        updateConfig(path, root -> {
            if (tools == null) {
                root.remove(CONFIG_KEY);
            } else {
                ArrayNode list = root.putArray(CONFIG_KEY);
                normalize(tools).forEach(list::add);
            }
        });
    }

    /** Apply one change to the subagent config file atomically, keeping every other key. */
    static void updateConfig(Path path, Consumer<ObjectNode> change) throws IOException {
        Path target = path.toAbsolutePath();
        Files.createDirectories(target.getParent());
        ObjectNode root = null;
        if (Files.exists(target)) {
            try {
                JsonNode existing = JSON.readTree(target.toFile());
                if (existing != null && existing.isObject()) root = (ObjectNode) existing;
            } catch (IOException | RuntimeException ignored) {
                // An unreadable previous file is replaced below.
            }
        }
        if (root == null) root = JSON.createObjectNode();
        change.accept(root);
        Path temp = Files.createTempFile(target.getParent(), "subagent-config-", ".tmp");
        try {
            JSON.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), root);
            try { Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temp); }
    }
}
