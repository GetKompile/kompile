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
import ai.kompile.cli.main.chat.agent.AgentLaunchDefaults;
import ai.kompile.cli.main.chat.roles.RoleAgentDefaults;
import ai.kompile.cli.main.chat.roles.RoleConfig;
import ai.kompile.cli.main.chat.roles.RoleLoader;
import ai.kompile.cli.main.chat.roles.RoleManager;
import ai.kompile.cli.main.sources.HarnessComponent;
import ai.kompile.cli.main.sources.HarnessSourceConfig;
import ai.kompile.cli.main.sources.HarnessSourceService;
import ai.kompile.cli.main.sync.PeerSearchClient;
import ai.kompile.cli.main.sync.SyncCatalog;
import ai.kompile.core.agent.CliAgentRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.function.Consumer;

/**
 * MCP tool for managing chat roles.
 * <p>
 * This tool allows agents (including subagents in passthrough mode) to:
 * - List all available roles
 * - Get details about a specific role
 * - Create new roles
 * - Update existing roles
 * - Delete roles
 * - Assign a role to the current agent
 * <p>
 * Exposed as an MCP tool so external agents (Claude, Codex, etc.) can
 * query and manage roles during delegation.
 */
public class RoleManagerTool implements CliTool {

    private final RoleManager roleManager;
    private final ObjectMapper objectMapper;
    private volatile Consumer<RoleConfig> chatActivationCallback;

    public RoleManagerTool(RoleManager roleManager, ObjectMapper objectMapper) {
        this.roleManager = roleManager;
        this.objectMapper = objectMapper;
    }

    /**
     * Wires this tool to the live interactive chat that owns its {@link RoleManager},
     * so {@code assign_role} without an explicit {@code agent} actually switches the
     * running agent instead of only updating {@code RoleManager} bookkeeping while
     * claiming it did. Left unset (null) for every {@code RoleManagerTool} instance
     * that has no such chat to notify — MCP server sessions (stdio/socket, each backed
     * by their own or a shared-pool {@link RoleManager}), headless/exec, eval and
     * harness runs — where {@code assign_role} must say so honestly instead.
     */
    public void setChatActivationCallback(Consumer<RoleConfig> chatActivationCallback) {
        this.chatActivationCallback = chatActivationCallback;
    }

    @Override
    public String id() {
        return "role_manager";
    }

    @Override
    public String description() {
        return "Manage chat roles. Supports operations: list_roles, get_role, create_role, update_role, delete_role, assign_role, get_agent_role. " +
               "Roles are agent personas with system prompts and optional per-agent model/thinking defaults. " +
               "Use list_roles to see available roles, assign_role to activate a role for the current agent or assign to a specific agent.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = objectMapper.createObjectNode();
        schema.put("type", "object");
        schema.set("required", objectMapper.createArrayNode()
                .add("action"));

        ObjectNode properties = objectMapper.createObjectNode();

        // action (required)
        ObjectNode actionNode = objectMapper.createObjectNode();
        actionNode.put("type", "string");
        actionNode.set("enum", objectMapper.createArrayNode()
                .add("list_roles")
                .add("get_role")
                .add("create_role")
                .add("update_role")
                .add("delete_role")
                .add("assign_role")
                .add("get_agent_role"));
        actionNode.put("description", "The role management action to perform");
        properties.set("action", actionNode);

        // name (for get_role, update_role, delete_role, assign_role)
        ObjectNode nameNode = objectMapper.createObjectNode();
        nameNode.put("type", "string");
        nameNode.put("description", "Role name (required for get_role, update_role, delete_role, assign_role)");
        properties.set("name", nameNode);

        // agent (optional, for assign_role)
        ObjectNode agentNode = objectMapper.createObjectNode();
        agentNode.put("type", "string");
        agentNode.put("description", "Registered agent to assign the role prompt to (for example codex, claude, opencode, gemini, or qwen). Per-agent role launch defaults apply to every delegatable agent: codex, claude, opencode, gemini, qwen, pi. If omitted, assigns to the current session.");
        properties.set("agent", agentNode);

        // display_name (for create_role, update_role)
        ObjectNode displayNameNode = objectMapper.createObjectNode();
        displayNameNode.put("type", "string");
        displayNameNode.put("description", "Display name for the role");
        properties.set("display_name", displayNameNode);

        // description (for create_role, update_role)
        ObjectNode descNode = objectMapper.createObjectNode();
        descNode.put("type", "string");
        descNode.put("description", "Description of what this role does");
        properties.set("description", descNode);

        // category (for create_role, update_role)
        ObjectNode categoryNode = objectMapper.createObjectNode();
        categoryNode.put("type", "string");
        categoryNode.put("description", "Role category (e.g., development, research, devops, data)");
        properties.set("category", categoryNode);

        // system_prompt (for create_role, update_role)
        ObjectNode promptNode = objectMapper.createObjectNode();
        promptNode.put("type", "string");
        promptNode.put("description", "The system prompt that defines the role's behavior");
        properties.set("system_prompt", promptNode);

        properties.set("agent_defaults", agentDefaultsSchema());

        ObjectNode sourceNode = objectMapper.createObjectNode();
        sourceNode.put("type", "string");
        sourceNode.put("description", "Optional configured harness source name (or 'all') for list_roles/get_role.");
        properties.set("source", sourceNode);

        ObjectNode peerNode = objectMapper.createObjectNode();
        peerNode.put("type", "string");
        peerNode.put("description", "Optional paired TLS peer name (or 'all') for list_roles/get_role.");
        properties.set("peer", peerNode);

        ObjectNode includeSourcesNode = objectMapper.createObjectNode();
        includeSourcesNode.put("type", "boolean");
        includeSourcesNode.put("description", "For list_roles/get_role: include enabled harness sources supporting roles (auto-enabled when autoIncludeInSearch sources exist; pass false to opt out).");
        properties.set("include_sources", includeSourcesNode);

        ObjectNode includePeersNode = objectMapper.createObjectNode();
        includePeersNode.put("type", "boolean");
        includePeersNode.put("description", "For list_roles/get_role: also query paired TLS peers (default false).");
        properties.set("include_peers", includePeersNode);

        schema.set("properties", properties);
        return schema;
    }

    private ObjectNode agentDefaultsSchema() {
        ObjectNode defaults = objectMapper.createObjectNode();
        defaults.put("type", "object");
        defaults.put("additionalProperties", false);
        defaults.put("description", "Optional launch defaults by delegated agent. Explicit task model/thinking values override these defaults.");

        ObjectNode providers = defaults.putObject("properties");
        for (String agent : AgentLaunchDefaults.SUPPORTED_AGENTS) {
            ObjectNode provider = providers.putObject(agent);
            provider.put("type", "object");
            provider.put("additionalProperties", false);
            ObjectNode providerProperties = provider.putObject("properties");

            ObjectNode model = providerProperties.putObject("model");
            model.put("type", "string");
            model.put("description", "Default model for this agent when the role is selected.");

            ObjectNode thinking = providerProperties.putObject("thinking");
            thinking.put("type", "object");
            thinking.put("additionalProperties", false);
            ObjectNode thinkingProperties = thinking.putObject("properties");
            ObjectNode defaultThinking = thinkingProperties.putObject("default");
            defaultThinking.put("type", "string");
            defaultThinking.put("description", "Default thinking/effort value for this agent.");
            ObjectNode models = thinkingProperties.putObject("models");
            models.put("type", "object");
            models.put("description", "Exact model name to thinking/effort value.");
            models.set("additionalProperties", objectMapper.createObjectNode().put("type", "string"));
        }
        return defaults;
    }

    @Override
    public String permissionKey() {
        return "write"; // Role management includes write operations (create, update, delete, assign)
    }

    @Override
    public McpToolAnnotations mcpAnnotations() { return McpToolAnnotations.WRITE; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        String action = params.path("action").asText("");

        Path workDir = context != null && context.getWorkingDirectory() != null
                ? context.getWorkingDirectory()
                : roleManager.workingDirectory();
        try {
            return switch (action) {
                case "list_roles" -> listRoles(params, workDir);
                case "get_role" -> getRole(params, workDir);
                case "create_role" -> createRole(params, workDir);
                case "update_role" -> updateRole(params, workDir);
                case "delete_role" -> deleteRole(params, workDir);
                case "assign_role" -> assignRole(params);
                case "get_agent_role" -> getAgentRole(params);
                default -> errorResult("Unknown action: " + action + ". Valid actions: list_roles, get_role, create_role, update_role, delete_role, assign_role");
            };
        } catch (IllegalArgumentException e) {
            return errorResult(e.getMessage());
        } catch (Exception e) {
            return errorResult("Role operation failed: " + e.getMessage());
        }
    }

    private ToolResult listRoles(JsonNode params, Path workDir) {
        String explicitSource = params.path("source").asText("").trim();
        if (!explicitSource.isEmpty() && !"all".equalsIgnoreCase(explicitSource)) {
            return listSourceRoles(explicitSource, workDir);
        }
        String explicitPeer = params.path("peer").asText("").trim();
        if (!explicitPeer.isEmpty() && !"all".equalsIgnoreCase(explicitPeer)) {
            return listPeerRoles(explicitPeer);
        }

        roleManager.loadAllRoles();
        List<RoleConfig> roles = roleManager.getAllRoles();
        Map<String, List<String>> byCategory = roleManager.getRolesByCategory();
        String activeRole = roleManager.getActiveRoleName();

        StringBuilder sb = new StringBuilder();
        sb.append("Available Roles:\n\n");

        for (Map.Entry<String, List<String>> entry : byCategory.entrySet()) {
            sb.append("[").append(entry.getKey()).append("]\n");
            for (String roleName : entry.getValue()) {
                RoleConfig role = roleManager.getRole(roleName);
                if (role != null) {
                    String activeMarker = roleName.equals(activeRole) ? " [ACTIVE]" : "";
                    String builtInMarker = role.isBuiltIn() ? " (built-in)" : "";
                    sb.append("  - ").append(roleName).append(activeMarker).append(builtInMarker).append("\n");
                    sb.append("    ").append(role.getDescription()).append("\n");
                }
            }
            sb.append("\n");
        }

        if (activeRole != null) {
            sb.append("Current active role: ").append(activeRole).append("\n");
        } else {
            sb.append("No role currently active (using default agent)\n");
        }

        if (shouldQueryPeers(params)) {
            appendPeerRoleList(sb);
        }
        if (shouldQuerySources(params)) {
            appendSourceRoleList(sb, workDir);
        }

        return ToolResult.success(sb.toString().trim());
    }

    private ToolResult getRole(JsonNode params, Path workDir) {
        String name = params.path("name").asText("");
        if (name.isBlank()) {
            return errorResult("Parameter 'name' is required for get_role");
        }
        String explicitSource = params.path("source").asText("").trim();
        if (!explicitSource.isEmpty() && !"all".equalsIgnoreCase(explicitSource)) {
            return getRemoteRoleFromSource(explicitSource, name, workDir);
        }
        String explicitPeer = params.path("peer").asText("").trim();
        if (!explicitPeer.isEmpty() && !"all".equalsIgnoreCase(explicitPeer)) {
            return getRemoteRoleFromPeer(explicitPeer, name);
        }

        roleManager.loadAllRoles();
        RoleConfig role = roleManager.getRole(name);
        if (role == null) {
            if (shouldQuerySources(params)) {
                ToolResult remote = getRoleFromAnySource(name, workDir);
                if (remote != null) return remote;
            }
            if (shouldQueryPeers(params)) {
                ToolResult remote = getRoleFromAnyPeer(name);
                if (remote != null) return remote;
            }
            return errorResult("Role not found: " + name);
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Role: ").append(role.getName()).append("\n");
        sb.append("Display Name: ").append(role.getDisplayName()).append("\n");
        sb.append("Category: ").append(role.getCategory()).append("\n");
        sb.append("Description: ").append(role.getDescription()).append("\n");
        sb.append("Can Spawn Subagents: ").append(role.isCanSpawnSubagents()).append("\n");
        sb.append("Model Hint: ").append(role.getModelHint()).append("\n");
        sb.append("Agent Defaults: ").append(formatAgentDefaults(role.getAgentDefaults())).append("\n");
        sb.append("Tools: ").append(role.getEnabledTools().contains("*") ? "all" : role.getEnabledTools()).append("\n");
        if (role.getSourceFile() != null && !role.getSourceFile().isEmpty()) {
            sb.append("Source: ").append(role.getSourceFile()).append("\n");
        }
        sb.append("\nSystem Prompt:\n");
        sb.append(role.getSystemPrompt());

        return ToolResult.success(sb.toString());
    }

    private static boolean shouldQueryPeers(JsonNode params) {
        return params.path("include_peers").asBoolean(false)
                || !params.path("peer").asText("").trim().isEmpty();
    }

    private static boolean shouldQuerySources(JsonNode params) {
        if (!params.path("source").asText("").trim().isEmpty()) {
            return true;
        }
        if (params.has("include_sources")) {
            return params.path("include_sources").asBoolean(false);
        }
        if (shouldQueryPeers(params)) {
            return false;
        }
        try {
            Path home = KompileHome.homeDirectory().toPath();
            if (!Files.isRegularFile(HarnessSourceConfig.configFile(home))) {
                return false;
            }
            HarnessSourceConfig cfg = HarnessSourceConfig.load(home);
            for (HarnessSourceConfig.SourceEntry se : cfg.sources.values()) {
                if (se != null && se.enabled && se.autoIncludeInSearch && se.allowsRead()
                        && se.componentSet().contains(HarnessComponent.ROLES)) {
                    return true;
                }
            }
        } catch (Exception ignored) { }
        return false;
    }

    private ToolResult listSourceRoles(String sourceId, Path workDir) {
        try {
            HarnessSourceService svc = new HarnessSourceService(KompileHome.homeDirectory().toPath(), workDir);
            ObjectNode resp = svc.listItems(sourceId, HarnessComponent.ROLES, "", null, 0, 500);
            StringBuilder sb = new StringBuilder();
            sb.append("Remote Roles [source:").append(sourceId).append("]:\n");
            JsonNode items = resp.path("items");
            if (!items.isArray() || items.isEmpty()) {
                sb.append("  (none)\n");
            } else {
                for (JsonNode item : items) {
                    String path = item.path("path").asText("");
                    sb.append("  - ").append(roleNameFromPath(path)).append(" (").append(path).append(")\n");
                }
            }
            return ToolResult.success(sb.toString().trim());
        } catch (Exception e) {
            return errorResult("Failed to list roles from source '" + sourceId + "': " + e.getMessage());
        }
    }

    private ToolResult listPeerRoles(String peerName) {
        try {
            List<ObjectNode> items = PeerSearchClient.listFromPeer(
                    KompileHome.homeDirectory().toPath(), peerName, SyncCatalog.ROLES);
            StringBuilder sb = new StringBuilder();
            sb.append("Remote Roles [peer:").append(peerName).append("]:\n");
            if (items.isEmpty()) {
                sb.append("  (none)\n");
            } else {
                for (ObjectNode item : items) {
                    String path = item.path("path").asText("");
                    sb.append("  - ").append(roleNameFromPath(path)).append(" (").append(path).append(")\n");
                }
            }
            return ToolResult.success(sb.toString().trim());
        } catch (Exception e) {
            return errorResult("Failed to list roles from peer '" + peerName + "': " + e.getMessage());
        }
    }

    private void appendPeerRoleList(StringBuilder sb) {
        try {
            Path home = KompileHome.homeDirectory().toPath();
            for (String peerName : PeerSearchClient.listTlsPeers(home)) {
                try {
                    List<ObjectNode> items = PeerSearchClient.listFromPeer(home, peerName, SyncCatalog.ROLES);
                    if (items.isEmpty()) continue;
                    sb.append("\n[peer:").append(peerName).append(" roles]\n");
                    for (ObjectNode item : items) {
                        String path = item.path("path").asText("");
                        sb.append("  - ").append(roleNameFromPath(path)).append(" (").append(path).append(")\n");
                    }
                } catch (Exception ignored) { }
            }
        } catch (Exception ignored) { }
    }

    private void appendSourceRoleList(StringBuilder sb, Path workDir) {
        try {
            Path home = KompileHome.homeDirectory().toPath();
            if (!Files.isRegularFile(HarnessSourceConfig.configFile(home))) return;
            HarnessSourceConfig cfg = HarnessSourceConfig.load(home);
            HarnessSourceService svc = new HarnessSourceService(home, workDir);
            for (Map.Entry<String, HarnessSourceConfig.SourceEntry> e : cfg.sources.entrySet()) {
                HarnessSourceConfig.SourceEntry se = e.getValue();
                if (se == null || !se.enabled || !se.allowsRead()
                        || !se.componentSet().contains(HarnessComponent.ROLES)) continue;
                try {
                    ObjectNode resp = svc.listItems(e.getKey(), HarnessComponent.ROLES, "", null, 0, 500);
                    JsonNode items = resp.path("items");
                    if (!items.isArray() || items.isEmpty()) continue;
                    sb.append("\n[source:").append(e.getKey()).append(" roles]\n");
                    for (JsonNode item : items) {
                        String path = item.path("path").asText("");
                        sb.append("  - ").append(roleNameFromPath(path)).append(" (").append(path).append(")\n");
                    }
                } catch (Exception ignored) { }
            }
        } catch (Exception ignored) { }
    }

    private ToolResult getRemoteRoleFromSource(String sourceId, String name, Path workDir) {
        String candidate = name.endsWith(".md") ? name : name + ".md";
        try {
            HarnessSourceService svc = new HarnessSourceService(KompileHome.homeDirectory().toPath(), workDir);
            ObjectNode resp = svc.read(sourceId, HarnessComponent.ROLES, candidate, 1, 2000);
            return ToolResult.success("Role [source:" + sourceId + "]: " + roleNameFromPath(candidate) + "\n\n"
                    + resp.path("content").asText(""));
        } catch (Exception e) {
            return errorResult("Role '" + name + "' not found in source '" + sourceId + "': " + e.getMessage());
        }
    }

    private ToolResult getRemoteRoleFromPeer(String peerName, String name) {
        String candidate = name.endsWith(".md") ? name : name + ".md";
        try {
            ObjectNode resp = PeerSearchClient.readFromPeer(
                    KompileHome.homeDirectory().toPath(), peerName, SyncCatalog.ROLES, candidate, "global", 1, 2000);
            return ToolResult.success("Role [peer:" + peerName + "]: " + roleNameFromPath(candidate) + "\n\n"
                    + resp.path("content").asText(""));
        } catch (Exception e) {
            return errorResult("Role '" + name + "' not found on peer '" + peerName + "': " + e.getMessage());
        }
    }

    private ToolResult getRoleFromAnySource(String name, Path workDir) {
        try {
            Path home = KompileHome.homeDirectory().toPath();
            if (!Files.isRegularFile(HarnessSourceConfig.configFile(home))) return null;
            HarnessSourceConfig cfg = HarnessSourceConfig.load(home);
            for (Map.Entry<String, HarnessSourceConfig.SourceEntry> e : cfg.sources.entrySet()) {
                HarnessSourceConfig.SourceEntry se = e.getValue();
                if (se == null || !se.enabled || !se.allowsRead()
                        || !se.componentSet().contains(HarnessComponent.ROLES)) continue;
                ToolResult candidate = getRemoteRoleFromSource(e.getKey(), name, workDir);
                if (!candidate.isError()) return candidate;
            }
        } catch (Exception ignored) { }
        return null;
    }

    private ToolResult getRoleFromAnyPeer(String name) {
        try {
            for (String peerName : PeerSearchClient.listTlsPeers(KompileHome.homeDirectory().toPath())) {
                ToolResult candidate = getRemoteRoleFromPeer(peerName, name);
                if (!candidate.isError()) return candidate;
            }
        } catch (Exception ignored) { }
        return null;
    }

    private static String roleNameFromPath(String path) {
        if (path == null) return "";
        return path.endsWith(".md") ? path.substring(0, path.length() - 3) : path;
    }

    private ToolResult createRole(JsonNode params, Path workDir) {
        String name = params.path("name").asText("");
        if (name.isBlank()) {
            return errorResult("Parameter 'name' is required for create_role");
        }

        String displayName = params.path("display_name").asText(null);
        String description = params.path("description").asText(null);
        String category = params.path("category").asText("general");
        String systemPrompt = params.path("system_prompt").asText("");
        Map<String, RoleAgentDefaults> agentDefaults = parseAgentDefaults(params);

        if (systemPrompt.isBlank()) {
            return errorResult("Parameter 'system_prompt' is required for create_role");
        }

        String targetSource = resolveRoleWriteSource(params);
        if (targetSource != null) {
            return writeRemoteRole(targetSource, name, displayName, description, category, systemPrompt, agentDefaults, workDir, false);
        }

        try {
            RoleConfig role = roleManager.createRole(
                    name, displayName, description, category, systemPrompt, agentDefaults);

            return ToolResult.success("Role created successfully:\n" +
                    "  Name: " + role.getName() + "\n" +
                    "  Display Name: " + role.getDisplayName() + "\n" +
                    "  Category: " + role.getCategory() + "\n" +
                    "  Description: " + role.getDescription() + "\n" +
                    "  Agent Defaults: " + formatAgentDefaults(role.getAgentDefaults()) + "\n" +
                    "  Saved to: " + role.getSourceFile() + "\n\n" +
                    "Use assign_role to activate this role.");
        } catch (IOException e) {
            return errorResult("Failed to create role: " + e.getMessage());
        }
    }

    private ToolResult updateRole(JsonNode params, Path workDir) {
        String name = params.path("name").asText("");
        if (name.isBlank()) {
            return errorResult("Parameter 'name' is required for update_role");
        }

        String displayName = params.path("display_name").asText(null);
        String description = params.path("description").asText(null);
        String category = params.path("category").asText(null);
        String systemPrompt = params.path("system_prompt").asText(null);
        Map<String, RoleAgentDefaults> agentDefaults = parseAgentDefaults(params);

        String targetSource = resolveRoleWriteSource(params);
        if (targetSource != null) {
            return writeRemoteRole(targetSource, name, displayName, description, category, systemPrompt, agentDefaults, workDir, true);
        }

        try {
            RoleConfig role = roleManager.updateRole(
                    name, displayName, description, category, systemPrompt, agentDefaults);

            return ToolResult.success("Role updated successfully:\n" +
                    "  Name: " + role.getName() + "\n" +
                    "  Display Name: " + role.getDisplayName() + "\n" +
                    "  Category: " + role.getCategory() + "\n" +
                    "  Description: " + role.getDescription() + "\n" +
                    "  Agent Defaults: " + formatAgentDefaults(role.getAgentDefaults()));
        } catch (IOException e) {
            return errorResult("Failed to update role: " + e.getMessage());
        }
    }

    private ToolResult deleteRole(JsonNode params, Path workDir) {
        String name = params.path("name").asText("");
        if (name.isBlank()) {
            return errorResult("Parameter 'name' is required for delete_role");
        }

        String targetSource = resolveRoleWriteSource(params);
        if (targetSource != null) {
            try {
                HarnessSourceService svc = new HarnessSourceService(KompileHome.homeDirectory().toPath(), workDir);
                String relPath = name.endsWith(".md") ? name : name + ".md";
                ObjectNode resp = svc.deleteItem(targetSource, HarnessComponent.ROLES, relPath);
                if (resp.path("deleted").asBoolean(false)) {
                    return ToolResult.success("Role deleted: " + name + " (from source '" + targetSource + "')");
                }
                return errorResult("Role '" + name + "' not found in source '" + targetSource + "'.");
            } catch (Exception e) {
                return errorResult(HarnessSourceService.offlineStorageGuidance(
                        HarnessComponent.ROLES, targetSource, e.getMessage()));
            }
        }

        try {
            boolean deleted = roleManager.deleteRole(name);
            if (deleted) {
                return ToolResult.success("Role deleted: " + name);
            } else {
                return errorResult("Failed to delete role: " + name);
            }
        } catch (IOException e) {
            return errorResult("Failed to delete role: " + e.getMessage());
        }
    }

    private String resolveRoleWriteSource(JsonNode params) {
        String explicitSource = params.path("source").asText("").trim();
        if ("local".equalsIgnoreCase(explicitSource)) return null;
        if (!explicitSource.isEmpty() && !"all".equalsIgnoreCase(explicitSource)) return explicitSource;
        return HarnessSourceService.resolveDefaultWriteSource(
                KompileHome.homeDirectory().toPath(), HarnessComponent.ROLES);
    }

    private ToolResult writeRemoteRole(String sourceId,
                                       String name,
                                       String displayName,
                                       String description,
                                       String category,
                                       String systemPrompt,
                                       Map<String, RoleAgentDefaults> agentDefaults,
                                       Path workDir,
                                       boolean isUpdate) {
        try {
            HarnessSourceService svc = new HarnessSourceService(KompileHome.homeDirectory().toPath(), workDir);
            String relPath = name.endsWith(".md") ? name : name + ".md";
            RoleConfig existing = null;
            if (isUpdate) {
                ObjectNode readResp = svc.read(sourceId, HarnessComponent.ROLES, relPath, 1, 5000);
                existing = new RoleLoader(workDir).parseRoleContent(
                        Path.of(relPath), readResp.path("content").asText(""), false);
            }
            String resolvedDisplay = displayName != null ? displayName
                    : (existing != null ? existing.getDisplayName() : name);
            String resolvedDesc = description != null ? description
                    : (existing != null ? existing.getDescription() : "Role: " + name);
            String resolvedCat = category != null ? category
                    : (existing != null ? existing.getCategory() : "general");
            String resolvedPrompt = systemPrompt != null ? systemPrompt
                    : (existing != null ? existing.getSystemPrompt() : "");
            Map<String, RoleAgentDefaults> resolvedDefaults = (agentDefaults != null && !agentDefaults.isEmpty())
                    ? agentDefaults : (existing != null ? existing.getAgentDefaults() : Map.of());
            RoleConfig role = RoleConfig.builder()
                    .name(name)
                    .displayName(resolvedDisplay)
                    .description(resolvedDesc)
                    .category(resolvedCat)
                    .systemPrompt(resolvedPrompt)
                    .agentDefaults(resolvedDefaults)
                    .sourceFile("source:" + sourceId + "/" + relPath)
                    .isBuiltIn(false)
                    .build();
            svc.write(sourceId, HarnessComponent.ROLES, relPath, role.toMarkdown());
            return ToolResult.success((isUpdate ? "Role updated successfully:\n" : "Role created successfully:\n") +
                    "  Name: " + role.getName() + "\n" +
                    "  Display Name: " + role.getDisplayName() + "\n" +
                    "  Category: " + role.getCategory() + "\n" +
                    "  Description: " + role.getDescription() + "\n" +
                    "  Agent Defaults: " + formatAgentDefaults(role.getAgentDefaults()) + "\n" +
                    "  Saved to: source:" + sourceId + "/" + relPath);
        } catch (Exception e) {
            return errorResult(HarnessSourceService.offlineStorageGuidance(
                    HarnessComponent.ROLES, sourceId, e.getMessage()));
        }
    }

    private static final Set<String> VALID_AGENTS = new HashSet<>(CliAgentRegistry.commandNames());

    private ToolResult assignRole(JsonNode params) {
        String name = params.path("name").asText("");
        if (name.isBlank()) {
            return errorResult("Parameter 'name' is required for assign_role");
        }

        RoleConfig role = roleManager.getRole(name);
        if (role == null) {
            return errorResult("Role not found: " + name);
        }

        String agent = params.path("agent").asText("");
        if (!agent.isBlank()) {
            // Validate agent name before assignment
            String normalizedAgent = agent.toLowerCase().trim();
            if (!VALID_AGENTS.contains(normalizedAgent)) {
                return errorResult("Unknown agent: '" + agent + "'. Valid agents are: " + VALID_AGENTS);
            }
            // Assign role to a specific agent
            roleManager.setAgentRole(normalizedAgent, name);
            return ToolResult.success("Role '" + name + "' assigned to agent '" + normalizedAgent + "'.\n" +
                    "  Display Name: " + role.getDisplayName() + "\n" +
                    "  Description: " + role.getDescription() + "\n\n" +
                    "This agent will use this role's system prompt and launch defaults when spawned as a subagent.");
        }

        // Assign to current session
        roleManager.setActiveRole(name);
        Consumer<RoleConfig> callback = this.chatActivationCallback;
        if (callback != null) {
            callback.accept(role);
            return ToolResult.success("Role activated: " + role.getName() + "\n" +
                    "  Display Name: " + role.getDisplayName() + "\n" +
                    "  Description: " + role.getDescription() + "\n\n" +
                    "The chat agent will use this role's system prompt starting next turn.");
        }
        return ToolResult.success("Role activated: " + role.getName() + "\n" +
                "  Display Name: " + role.getDisplayName() + "\n" +
                "  Description: " + role.getDescription() + "\n\n" +
                "No active chat session is attached to this role manager, so the running agent " +
                "was not changed. Use /role in the interactive chat, or assign_role with an " +
                "explicit agent to persist a default for future launches.");
    }

    private ToolResult getAgentRole(JsonNode params) {
        String agent = params.path("agent").asText("");
        if (agent.isBlank()) {
            return errorResult("Parameter 'agent' is required for get_agent_role");
        }

        String roleName = roleManager.getAgentRole(agent);
        if (roleName == null) {
            return ToolResult.success("No role assigned to agent '" + agent + "'");
        }

        RoleConfig role = roleManager.getRole(roleName);
        if (role == null) {
            return ToolResult.success("Agent '" + agent + "' has role '" + roleName + "' (role config not found)");
        }

        return ToolResult.success("Agent '" + agent + "' has role: " + role.getName() + "\n" +
                "  Display Name: " + role.getDisplayName() + "\n" +
                "  Description: " + role.getDescription() + "\n\n" +
                "  Agent Defaults: " + formatAgentDefaults(role.getAgentDefaults()) + "\n\n" +
                "System Prompt:\n" + role.getSystemPrompt());
    }

    static Map<String, RoleAgentDefaults> parseAgentDefaults(JsonNode params) {
        if (params == null || !params.has("agent_defaults")) {
            return null;
        }

        JsonNode defaultsNode = params.get("agent_defaults");
        if (defaultsNode == null || defaultsNode.isNull()) {
            return Map.of();
        }
        if (!defaultsNode.isObject()) {
            throw new IllegalArgumentException("Parameter 'agent_defaults' must be an object");
        }

        Map<String, RoleAgentDefaults> defaults = new LinkedHashMap<>();
        var providers = defaultsNode.fields();
        while (providers.hasNext()) {
            Map.Entry<String, JsonNode> providerEntry = providers.next();
            String agent = providerEntry.getKey().trim().toLowerCase(java.util.Locale.ROOT);
            if (!AgentLaunchDefaults.SUPPORTED_AGENTS.contains(agent)) {
                throw new IllegalArgumentException(
                        "Unknown agent default '" + providerEntry.getKey()
                                + "'. Supported agents: " + AgentLaunchDefaults.SUPPORTED_AGENTS);
            }

            JsonNode provider = providerEntry.getValue();
            if (provider == null || !provider.isObject()) {
                throw new IllegalArgumentException(
                        "agent_defaults." + agent + " must be an object");
            }
            validateFields(provider, Set.of("model", "thinking"), "agent_defaults." + agent);

            String model = optionalText(provider, "model", "agent_defaults." + agent + ".model");
            String defaultThinking = null;
            Map<String, String> thinkingByModel = new LinkedHashMap<>();
            JsonNode thinking = provider.get("thinking");
            if (thinking != null && !thinking.isNull()) {
                if (!thinking.isObject()) {
                    throw new IllegalArgumentException(
                            "agent_defaults." + agent + ".thinking must be an object");
                }
                validateFields(thinking, Set.of("default", "models"),
                        "agent_defaults." + agent + ".thinking");
                defaultThinking = optionalText(thinking, "default",
                        "agent_defaults." + agent + ".thinking.default");

                JsonNode models = thinking.get("models");
                if (models != null && !models.isNull()) {
                    if (!models.isObject()) {
                        throw new IllegalArgumentException(
                                "agent_defaults." + agent + ".thinking.models must be an object");
                    }
                    var modelEntries = models.fields();
                    while (modelEntries.hasNext()) {
                        Map.Entry<String, JsonNode> modelEntry = modelEntries.next();
                        if (!modelEntry.getValue().isTextual()) {
                            throw new IllegalArgumentException(
                                    "Thinking for model '" + modelEntry.getKey() + "' must be a string");
                        }
                        thinkingByModel.put(modelEntry.getKey(), modelEntry.getValue().asText());
                    }
                }
            }

            RoleAgentDefaults providerDefaults =
                    new RoleAgentDefaults(model, defaultThinking, thinkingByModel);
            if (!providerDefaults.isEmpty()) {
                defaults.put(agent, providerDefaults);
            }
        }
        return Map.copyOf(defaults);
    }

    private static String optionalText(JsonNode node, String field, String path) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw new IllegalArgumentException(path + " must be a string");
        }
        return value.asText();
    }

    private static void validateFields(JsonNode node, Set<String> allowed, String path) {
        var names = node.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            if (!allowed.contains(name)) {
                throw new IllegalArgumentException("Unknown field '" + path + "." + name + "'");
            }
        }
    }

    private static String formatAgentDefaults(Map<String, RoleAgentDefaults> defaults) {
        if (defaults == null || defaults.isEmpty()) {
            return "none";
        }
        StringJoiner joiner = new StringJoiner("; ");
        defaults.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> joiner.add(entry.getKey() + "=" + entry.getValue()));
        return joiner.toString();
    }

    private static ToolResult errorResult(String message) {
        return new ToolResult("Role Manager Error", message, Map.of(), true);
    }
}
