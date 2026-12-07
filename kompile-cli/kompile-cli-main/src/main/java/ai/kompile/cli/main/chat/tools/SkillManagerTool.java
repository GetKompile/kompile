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
import ai.kompile.cli.main.chat.skill.CustomSkillLoader;
import ai.kompile.cli.main.chat.skill.SkillConfig;
import ai.kompile.cli.main.chat.skill.SkillRegistry;
import ai.kompile.cli.main.chat.skill.SkillPathPolicy;
import ai.kompile.cli.main.chat.skill.SkillsMarkdownGenerator;
import ai.kompile.cli.main.sources.HarnessComponent;
import ai.kompile.cli.main.sources.HarnessSourceConfig;
import ai.kompile.cli.main.sources.HarnessSourceService;
import ai.kompile.cli.main.sync.PeerSearchClient;
import ai.kompile.cli.main.sync.SyncCatalog;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * MCP tool for managing kompile skills (slash command prompt templates).
 * <p>
 * This tool allows agents to:
 * - List all available skills (built-in and custom)
 * - Get details about a specific skill
 * - Create new custom skills
 * - Update existing custom skills
 * - Delete custom skills
 * - Generate skills.md markdown
 * - Expand a skill's template with arguments
 * <p>
 * Skills are stored as Markdown files with YAML frontmatter in
 * {@code ~/.kompile/skills/} (user scope) or {@code .kompile/skills/} (project scope).
 */
public class SkillManagerTool implements CliTool {

    private final ObjectMapper objectMapper;
    private final Path workingDirectory;

    public SkillManagerTool(ObjectMapper objectMapper, Path workingDirectory) {
        this.objectMapper = objectMapper;
        this.workingDirectory = workingDirectory;
    }

    @Override
    public String id() {
        return "skill_manager";
    }

    @Override
    public String description() {
        return "Manage kompile skills (slash command prompt templates). Supports operations: list_skills, get_skill, create_skill, update_skill, delete_skill, generate_markdown, expand_template, scan_provider_skills. " +
               "Skills are reusable prompt templates invoked as /skillname [args] in chat. " +
               "Use scan_provider_skills to read project-local Claude/Codex/Gemini/Qwen/OpenCode skill or command files for cross-CLI reuse.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = objectMapper.createObjectNode();
        schema.put("type", "object");
        schema.set("required", objectMapper.createArrayNode().add("action"));

        ObjectNode properties = objectMapper.createObjectNode();

        // action (required)
        ObjectNode actionNode = objectMapper.createObjectNode();
        actionNode.put("type", "string");
        actionNode.set("enum", objectMapper.createArrayNode()
                .add("list_skills")
                .add("get_skill")
                .add("create_skill")
                .add("update_skill")
                .add("delete_skill")
                .add("generate_markdown")
                .add("expand_template")
                .add("scan_provider_skills"));
        actionNode.put("description", "The skill management action to perform");
        properties.set("action", actionNode);

        // name (for get, create, update, delete, expand)
        ObjectNode nameNode = objectMapper.createObjectNode();
        nameNode.put("type", "string");
        nameNode.put("description", "Skill name (required for get_skill, create_skill, update_skill, delete_skill, expand_template). Must start with a letter; letters, digits, hyphens, underscores only.");
        properties.set("name", nameNode);

        // description (for create, update)
        ObjectNode descNode = objectMapper.createObjectNode();
        descNode.put("type", "string");
        descNode.put("description", "Description of what the skill does (for create_skill, update_skill)");
        properties.set("description", descNode);

        // source (for provider scan or configured harness source)
        ObjectNode sourceNode = objectMapper.createObjectNode();
        sourceNode.put("type", "string");
        sourceNode.put("description", "Provider filter for scan_provider_skills (claude-code|codex|gemini|qwen|opencode), or configured harness source name (or 'all') for list_skills/get_skill.");
        properties.set("source", sourceNode);

        ObjectNode peerNode = objectMapper.createObjectNode();
        peerNode.put("type", "string");
        peerNode.put("description", "Optional paired TLS peer name (or 'all') for list_skills/get_skill.");
        properties.set("peer", peerNode);

        ObjectNode includeSourcesNode = objectMapper.createObjectNode();
        includeSourcesNode.put("type", "boolean");
        includeSourcesNode.put("description", "For list_skills/get_skill: include enabled harness sources supporting skills (auto-enabled when autoIncludeInSearch sources exist; pass false to opt out).");
        properties.set("include_sources", includeSourcesNode);

        ObjectNode includePeersNode = objectMapper.createObjectNode();
        includePeersNode.put("type", "boolean");
        includePeersNode.put("description", "For list_skills/get_skill: also query paired TLS peers (default false).");
        properties.set("include_peers", includePeersNode);

        // query (for provider scan)
        ObjectNode queryNode = objectMapper.createObjectNode();
        queryNode.put("type", "string");
        queryNode.put("description", "Optional text filter for scan_provider_skills");
        properties.set("query", queryNode);

        // category (for create, update, list filter)
        ObjectNode categoryNode = objectMapper.createObjectNode();
        categoryNode.put("type", "string");
        categoryNode.put("description", "Skill category (e.g., git, code, debug, devops, custom). For list_skills: filter by category. For create_skill/update_skill: set the category.");
        properties.set("category", categoryNode);

        // prompt_template (for create, update)
        ObjectNode templateNode = objectMapper.createObjectNode();
        templateNode.put("type", "string");
        templateNode.put("description", "The prompt template text. Use {{args}} where user arguments should be inserted. Required for create_skill.");
        properties.set("prompt_template", templateNode);

        // tools (for create, update)
        ObjectNode toolsNode = objectMapper.createObjectNode();
        toolsNode.put("type", "string");
        toolsNode.put("description", "Comma-separated list of allowed tools (e.g., 'bash, read, grep, glob'), or '*' for all tools. For create_skill/update_skill.");
        properties.set("tools", toolsNode);

        // display_name (for create, update)
        ObjectNode displayNameNode = objectMapper.createObjectNode();
        displayNameNode.put("type", "string");
        displayNameNode.put("description", "Human-readable display name for the skill (for create_skill, update_skill)");
        properties.set("display_name", displayNameNode);

        // model_hint (for create, update)
        ObjectNode modelNode = objectMapper.createObjectNode();
        modelNode.put("type", "string");
        modelNode.put("description", "Suggested model for this skill (for create_skill, update_skill). Optional.");
        properties.set("model_hint", modelNode);

        // project_scope (for create)
        ObjectNode scopeNode = objectMapper.createObjectNode();
        scopeNode.put("type", "boolean");
        scopeNode.put("description", "Select project .kompile/skills (true) or user ~/.kompile/skills (false). Create defaults to user; update/delete default to project first, then user, modifying only one scope.");
        properties.set("project_scope", scopeNode);

        ObjectNode layoutNode = objectMapper.createObjectNode();
        layoutNode.put("type", "string");
        layoutNode.set("enum", objectMapper.createArrayNode().add("flat").add("package"));
        layoutNode.put("description", "create_skill layout: flat (default) writes <name>.md; package writes <name>/SKILL.md. Updates preserve the existing layout; deleting a package removes its supporting files too.");
        properties.set("layout", layoutNode);

        // args (for expand_template)
        ObjectNode argsNode = objectMapper.createObjectNode();
        argsNode.put("type", "string");
        argsNode.put("description", "Arguments to substitute into the skill's {{args}} placeholder (for expand_template)");
        properties.set("args", argsNode);

        // compact (for generate_markdown)
        ObjectNode compactNode = objectMapper.createObjectNode();
        compactNode.put("type", "boolean");
        compactNode.put("description", "If true, generate compact listing instead of full document (for generate_markdown). Default: false.");
        properties.set("compact", compactNode);

        schema.set("properties", properties);
        return schema;
    }

    @Override
    public String permissionKey() {
        return "write";
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        String action = params.path("action").asText("");

        try {
            return switch (action) {
                case "list_skills" -> listSkills(params);
                case "get_skill" -> getSkill(params);
                case "create_skill" -> createSkill(params);
                case "update_skill" -> updateSkill(params);
                case "delete_skill" -> deleteSkill(params);
                case "generate_markdown" -> generateMarkdown(params);
                case "expand_template" -> expandTemplate(params);
                case "scan_provider_skills" -> scanProviderSkills(params);
                default -> errorResult("Unknown action: " + action + ". Valid actions: list_skills, get_skill, create_skill, update_skill, delete_skill, generate_markdown, expand_template, scan_provider_skills");
            };
        } catch (IllegalArgumentException e) {
            return errorResult(e.getMessage());
        } catch (Exception e) {
            return errorResult("Skill operation failed: " + e.getMessage());
        }
    }

    // ── Actions ──────────────────────────────────────────────────────────────

    private ToolResult listSkills(JsonNode params) {
        String explicitSource = params.path("source").asText("").trim();
        if (!explicitSource.isEmpty() && !"all".equalsIgnoreCase(explicitSource)) {
            return listSourceSkills(explicitSource);
        }
        String explicitPeer = params.path("peer").asText("").trim();
        if (!explicitPeer.isEmpty() && !"all".equalsIgnoreCase(explicitPeer)) {
            return listPeerSkills(explicitPeer);
        }

        SkillRegistry registry = loadRegistry();
        String categoryFilter = params.path("category").asText(null);

        Collection<SkillConfig> skills;
        if (categoryFilter != null && !categoryFilter.isBlank()) {
            skills = registry.getByCategory(categoryFilter);
        } else {
            skills = registry.all();
        }

        StringBuilder sb = new StringBuilder();
        if (skills.isEmpty()) {
            sb.append("No local skills found")
                    .append(categoryFilter != null ? " in category: " + categoryFilter : "")
                    .append(".\n");
        } else {
            // Group by category for display
            Map<String, List<SkillConfig>> byCategory = skills.stream()
                    .collect(Collectors.groupingBy(
                            s -> s.getCategory() != null ? s.getCategory() : "general",
                            LinkedHashMap::new,
                            Collectors.toList()));

            sb.append("Available Skills:\n\n");

            int total = 0;
            int builtInCount = 0;
            int customCount = 0;

            for (Map.Entry<String, List<SkillConfig>> entry : byCategory.entrySet()) {
                sb.append("[").append(entry.getKey()).append("]\n");
                for (SkillConfig skill : entry.getValue()) {
                    String source = skill.isBuiltIn() ? "(built-in)" : "(custom)";
                    sb.append("  /").append(skill.getName()).append(" ").append(source).append("\n");
                    sb.append("    ").append(skill.getDescription()).append("\n");
                    total++;
                    if (skill.isBuiltIn()) builtInCount++;
                    else customCount++;
                }
                sb.append("\n");
            }

            sb.append("Total: ").append(total).append(" skills (")
                    .append(builtInCount).append(" built-in, ")
                    .append(customCount).append(" custom)\n");
            sb.append("Categories: ").append(String.join(", ", registry.categories()));
        }

        if (shouldQueryPeers(params)) {
            appendPeerSkillList(sb);
        }
        if (shouldQuerySources(params)) {
            appendSourceSkillList(sb);
        }

        return ToolResult.success(sb.toString());
    }

    private ToolResult getSkill(JsonNode params) {
        String name = params.path("name").asText("");
        if (name.isBlank()) {
            return errorResult("Parameter 'name' is required for get_skill");
        }
        String explicitSource = params.path("source").asText("").trim();
        if (!explicitSource.isEmpty() && !"all".equalsIgnoreCase(explicitSource)) {
            return getRemoteSkillFromSource(explicitSource, name);
        }
        String explicitPeer = params.path("peer").asText("").trim();
        if (!explicitPeer.isEmpty() && !"all".equalsIgnoreCase(explicitPeer)) {
            return getRemoteSkillFromPeer(explicitPeer, name);
        }

        SkillRegistry registry = loadRegistry();
        SkillConfig skill = registry.get(name);
        if (skill == null) {
            if (shouldQuerySources(params)) {
                ToolResult remote = getSkillFromAnySource(name);
                if (remote != null) return remote;
            }
            if (shouldQueryPeers(params)) {
                ToolResult remote = getSkillFromAnyPeer(name);
                if (remote != null) return remote;
            }
            return errorResult("Skill not found: " + name + ". Available: " + String.join(", ", registry.names()));
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Skill: /").append(skill.getName()).append("\n");
        sb.append("Display Name: ").append(skill.getDisplayName()).append("\n");
        sb.append("Category: ").append(skill.getCategory()).append("\n");
        sb.append("Source: ").append(skill.isBuiltIn() ? "built-in" : "custom").append("\n");
        sb.append("Description: ").append(skill.getDescription()).append("\n");
        if (skill.getAllowedTools() != null && !skill.getAllowedTools().isEmpty()) {
            if (skill.getAllowedTools().contains("*")) {
                sb.append("Tools: all\n");
            } else {
                sb.append("Tools: ").append(String.join(", ", skill.getAllowedTools())).append("\n");
            }
        } else {
            sb.append("Tools: inherit\n");
        }
        if (skill.getModelHint() != null) {
            sb.append("Model Hint: ").append(skill.getModelHint()).append("\n");
        }
        sb.append("\nPrompt Template:\n");
        sb.append(skill.getPromptTemplate());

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
                        && se.componentSet().contains(HarnessComponent.SKILLS)) {
                    return true;
                }
            }
        } catch (Exception ignored) { }
        return false;
    }

    private ToolResult listSourceSkills(String sourceId) {
        try {
            HarnessSourceService svc = new HarnessSourceService(KompileHome.homeDirectory().toPath(), workingDirectory);
            ObjectNode resp = svc.listItems(sourceId, HarnessComponent.SKILLS, "", null, 0, 500);
            StringBuilder sb = new StringBuilder();
            sb.append("Remote Skills [source:").append(sourceId).append("]:\n");
            JsonNode items = resp.path("items");
            if (!items.isArray() || items.isEmpty()) {
                sb.append("  (none)\n");
            } else {
                for (JsonNode item : items) {
                    String path = item.path("path").asText("");
                    sb.append("  /").append(skillNameFromRelativePath(path)).append(" (").append(path).append(")\n");
                }
            }
            return ToolResult.success(sb.toString());
        } catch (Exception e) {
            return errorResult("Failed to list skills from source '" + sourceId + "': " + e.getMessage());
        }
    }

    private ToolResult listPeerSkills(String peerName) {
        try {
            List<ObjectNode> items = PeerSearchClient.listFromPeer(
                    KompileHome.homeDirectory().toPath(), peerName, SyncCatalog.SKILLS);
            StringBuilder sb = new StringBuilder();
            sb.append("Remote Skills [peer:").append(peerName).append("]:\n");
            if (items.isEmpty()) {
                sb.append("  (none)\n");
            } else {
                for (ObjectNode item : items) {
                    String path = item.path("path").asText("");
                    sb.append("  /").append(skillNameFromRelativePath(path)).append(" (").append(path).append(")\n");
                }
            }
            return ToolResult.success(sb.toString());
        } catch (Exception e) {
            return errorResult("Failed to list skills from peer '" + peerName + "': " + e.getMessage());
        }
    }

    private void appendPeerSkillList(StringBuilder sb) {
        try {
            Path home = KompileHome.homeDirectory().toPath();
            for (String peerName : PeerSearchClient.listTlsPeers(home)) {
                try {
                    List<ObjectNode> items = PeerSearchClient.listFromPeer(home, peerName, SyncCatalog.SKILLS);
                    if (items.isEmpty()) continue;
                    sb.append("\n[peer:").append(peerName).append(" skills]\n");
                    for (ObjectNode item : items) {
                        String path = item.path("path").asText("");
                        sb.append("  /").append(skillNameFromRelativePath(path)).append(" (").append(path).append(")\n");
                    }
                } catch (Exception ignored) { }
            }
        } catch (Exception ignored) { }
    }

    private void appendSourceSkillList(StringBuilder sb) {
        try {
            Path home = KompileHome.homeDirectory().toPath();
            if (!Files.isRegularFile(HarnessSourceConfig.configFile(home))) return;
            HarnessSourceConfig cfg = HarnessSourceConfig.load(home);
            HarnessSourceService svc = new HarnessSourceService(home, workingDirectory);
            for (Map.Entry<String, HarnessSourceConfig.SourceEntry> e : cfg.sources.entrySet()) {
                HarnessSourceConfig.SourceEntry se = e.getValue();
                if (se == null || !se.enabled || !se.allowsRead()
                        || !se.componentSet().contains(HarnessComponent.SKILLS)) continue;
                try {
                    ObjectNode resp = svc.listItems(e.getKey(), HarnessComponent.SKILLS, "", null, 0, 500);
                    JsonNode items = resp.path("items");
                    if (!items.isArray() || items.isEmpty()) continue;
                    sb.append("\n[source:").append(e.getKey()).append(" skills]\n");
                    for (JsonNode item : items) {
                        String path = item.path("path").asText("");
                        sb.append("  /").append(skillNameFromRelativePath(path)).append(" (").append(path).append(")\n");
                    }
                } catch (Exception ignored) { }
            }
        } catch (Exception ignored) { }
    }

    private ToolResult getRemoteSkillFromSource(String sourceId, String name) {
        String clean = name.startsWith("/") ? name.substring(1) : name;
        HarnessSourceService svc = new HarnessSourceService(KompileHome.homeDirectory().toPath(), workingDirectory);
        for (String candidate : skillPathCandidates(clean)) {
            try {
                ObjectNode resp = svc.read(sourceId, HarnessComponent.SKILLS, candidate, 1, 2000);
                return ToolResult.success("Skill [source:" + sourceId + "]: /" + clean + " (" + candidate + ")\n\n"
                        + resp.path("content").asText(""));
            } catch (Exception ignored) { }
        }
        return errorResult("Skill '" + name + "' not found in source '" + sourceId + "'.");
    }

    private ToolResult getRemoteSkillFromPeer(String peerName, String name) {
        String clean = name.startsWith("/") ? name.substring(1) : name;
        Path home = KompileHome.homeDirectory().toPath();
        for (String candidate : skillPathCandidates(clean)) {
            try {
                ObjectNode resp = PeerSearchClient.readFromPeer(
                        home, peerName, SyncCatalog.SKILLS, candidate, "global", 1, 2000);
                return ToolResult.success("Skill [peer:" + peerName + "]: /" + clean + " (" + candidate + ")\n\n"
                        + resp.path("content").asText(""));
            } catch (Exception ignored) { }
        }
        return errorResult("Skill '" + name + "' not found on peer '" + peerName + "'.");
    }

    private ToolResult getSkillFromAnySource(String name) {
        try {
            Path home = KompileHome.homeDirectory().toPath();
            if (!Files.isRegularFile(HarnessSourceConfig.configFile(home))) return null;
            HarnessSourceConfig cfg = HarnessSourceConfig.load(home);
            for (Map.Entry<String, HarnessSourceConfig.SourceEntry> e : cfg.sources.entrySet()) {
                HarnessSourceConfig.SourceEntry se = e.getValue();
                if (se == null || !se.enabled || !se.allowsRead()
                        || !se.componentSet().contains(HarnessComponent.SKILLS)) continue;
                ToolResult candidate = getRemoteSkillFromSource(e.getKey(), name);
                if (!candidate.isError()) return candidate;
            }
        } catch (Exception ignored) { }
        return null;
    }

    private ToolResult getSkillFromAnyPeer(String name) {
        try {
            for (String peerName : PeerSearchClient.listTlsPeers(KompileHome.homeDirectory().toPath())) {
                ToolResult candidate = getRemoteSkillFromPeer(peerName, name);
                if (!candidate.isError()) return candidate;
            }
        } catch (Exception ignored) { }
        return null;
    }

    private static List<String> skillPathCandidates(String clean) {
        if (clean.endsWith(".md")) {
            return List.of(clean);
        }
        return List.of(clean + ".md", clean + "/SKILL.md");
    }

    private static String skillNameFromRelativePath(String path) {
        if (path == null || path.isEmpty()) return "";
        String norm = path.replace('\\', '/');
        if (norm.endsWith("/SKILL.md")) {
            return norm.substring(0, norm.length() - "/SKILL.md".length());
        }
        if (norm.endsWith(".md")) {
            return norm.substring(0, norm.length() - 3);
        }
        return norm;
    }

    private ToolResult createSkill(JsonNode params) throws IOException {
        String name = params.path("name").asText("");
        if (name.isBlank()) {
            return errorResult("Parameter 'name' is required for create_skill");
        }
        if (!SkillRegistry.isInvokableName(name)) {
            return errorResult("Invalid or reserved skill name '" + name
                    + "'. Use a letter-led identifier that does not conflict with a chat command.");
        }

        // Check if built-in
        SkillRegistry builtInCheck = new SkillRegistry();
        if (builtInCheck.get(name) != null) {
            return errorResult("Cannot create skill '" + name + "': a built-in skill with that name already exists.");
        }

        String promptTemplate = params.path("prompt_template").asText("");
        if (promptTemplate.isBlank()) {
            promptTemplate = "Perform the task described below. {{args}}\n\nFollow these steps:\n1. Analyze the request\n2. Implement the solution\n3. Verify the result\n";
        }

        String description = params.path("description").asText("Custom skill");
        String category = params.path("category").asText("custom");
        String displayName = params.path("display_name").asText(null);
        String tools = params.path("tools").asText(null);
        String modelHint = params.path("model_hint").asText(null);
        boolean projectScope = params.path("project_scope").asBoolean(false);
        String layout = params.path("layout").asText("flat");
        if (!layout.equals("flat") && !layout.equals("package")) {
            return errorResult("layout must be flat or package");
        }

        String markdown = buildSkillMarkdown(name, displayName, description, category, tools, modelHint, promptTemplate);
        String targetSource = resolveSkillWriteSource(params, projectScope);
        if (targetSource != null) {
            String relPath = layout.equals("package") ? (name + "/SKILL.md") : (name + ".md");
            try {
                HarnessSourceService svc = new HarnessSourceService(KompileHome.homeDirectory().toPath(), workingDirectory);
                svc.write(targetSource, HarnessComponent.SKILLS, relPath, markdown);
                return ToolResult.success("Skill created successfully:\n" +
                        "  Name: /" + name + "\n" +
                        "  Category: " + category + "\n" +
                        "  Description: " + description + "\n" +
                        "  Source: " + targetSource + "\n" +
                        "  Path: " + relPath + "\n\n" +
                        "Use /" + name + " in chat to invoke this skill.");
            } catch (Exception e) {
                return errorResult(HarnessSourceService.offlineStorageGuidance(
                        HarnessComponent.SKILLS, targetSource, e.getMessage()));
            }
        }

        Path targetDir;
        if (projectScope) {
            targetDir = workingDirectory.resolve(".kompile").resolve("skills");
        } else {
            targetDir = KompileHome.homeDirectory().toPath().resolve("skills");
        }

        Path packaged = SkillPathPolicy.resolvePackage(targetDir, name);
        if (SkillPathPolicy.existing(targetDir, name) != null
                || Files.exists(packaged.getParent(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return errorResult("Skill file or package already exists: " + name + ". Use update_skill.");
        }
        Path skillFile = layout.equals("package") ? packaged : SkillPathPolicy.resolve(targetDir, name);
        Files.createDirectories(targetDir);
        if (layout.equals("package")) Files.createDirectory(packaged.getParent());

        Files.writeString(skillFile, markdown,
                java.nio.file.StandardOpenOption.CREATE_NEW,
                java.nio.file.StandardOpenOption.WRITE);

        String scope = projectScope ? "project" : "user";
        return ToolResult.success("Skill created successfully:\n" +
                "  Name: /" + name + "\n" +
                "  Category: " + category + "\n" +
                "  Description: " + description + "\n" +
                "  Scope: " + scope + "\n" +
                "  File: " + skillFile + "\n\n" +
                "Use /" + name + " in chat to invoke this skill.");
    }

    private ToolResult updateSkill(JsonNode params) throws IOException {
        String name = params.path("name").asText("");
        if (!SkillRegistry.isInvokableName(name)) {
            return errorResult("Invalid or reserved skill name for update_skill: " + name);
        }

        // Check built-in
        SkillRegistry builtInCheck = new SkillRegistry();
        if (builtInCheck.get(name) != null) {
            return errorResult("Cannot update built-in skill: " + name);
        }

        String targetSource = resolveSkillWriteSource(params, params.path("project_scope").asBoolean(false));
        if (targetSource != null) {
            return updateRemoteSkill(targetSource, name, params);
        }

        Path existingFile = findMutableSkill(params, name);
        if (existingFile == null) {
            return errorResult("Custom skill not found in selected .kompile scope: " + name
                    + ". Bundled/provider skills are read-only; create a user or project override.");
        }

        // Load current skill to preserve fields not being updated
        CustomSkillLoader loader = new CustomSkillLoader(workingDirectory);
        SkillConfig current = loader.parseSkillFile(existingFile);
        if (current == null) {
            return errorResult("Failed to parse existing skill file: " + existingFile);
        }

        // Apply updates (only override fields that are provided)
        String description = params.has("description") ? params.path("description").asText() : current.getDescription();
        String category = params.has("category") ? params.path("category").asText() : current.getCategory();
        String displayName = params.has("display_name") ? params.path("display_name").asText() : current.getDisplayName();
        String promptTemplate = params.has("prompt_template") ? params.path("prompt_template").asText() : current.getPromptTemplate();
        String modelHint = params.has("model_hint") ? params.path("model_hint").asText() : current.getModelHint();

        String tools;
        if (params.has("tools")) {
            tools = params.path("tools").asText(null);
        } else if (current.getAllowedTools() != null && !current.getAllowedTools().isEmpty()) {
            tools = String.join(", ", current.getAllowedTools());
        } else {
            tools = null;
        }

        // Rewrite file
        StringBuilder content = new StringBuilder();
        content.append("---\n");
        content.append("name: ").append(name).append("\n");
        if (displayName != null && !displayName.isBlank() && !displayName.equals(name)) {
            content.append("display_name: ").append(displayName).append("\n");
        }
        content.append("description: ").append(description).append("\n");
        content.append("category: ").append(category).append("\n");
        if (tools != null && !tools.isBlank()) {
            content.append("tools: ").append(tools).append("\n");
        }
        if (modelHint != null && !modelHint.isBlank()) {
            content.append("model: ").append(modelHint).append("\n");
        }
        content.append("---\n");
        content.append(promptTemplate);

        Files.writeString(existingFile, content.toString(),
                java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                java.nio.file.StandardOpenOption.WRITE,
                java.nio.file.LinkOption.NOFOLLOW_LINKS);

        return ToolResult.success("Skill updated successfully:\n" +
                "  Name: /" + name + "\n" +
                "  Category: " + category + "\n" +
                "  Description: " + description + "\n" +
                "  File: " + existingFile);
    }

    private ToolResult deleteSkill(JsonNode params) throws IOException {
        String name = params.path("name").asText("");
        if (!SkillRegistry.isInvokableName(name)) {
            return errorResult("Invalid or reserved skill name for delete_skill: " + name);
        }

        // Check built-in
        SkillRegistry builtInCheck = new SkillRegistry();
        if (builtInCheck.get(name) != null) {
            return errorResult("Cannot delete built-in skill: " + name);
        }

        String targetSource = resolveSkillWriteSource(params, params.path("project_scope").asBoolean(false));
        if (targetSource != null) {
            return deleteRemoteSkill(targetSource, name);
        }

        Path entry = findMutableSkill(params, name);
        if (entry == null) {
            return errorResult("Custom skill not found in selected .kompile scope: " + name
                    + ". Bundled/provider skills are read-only.");
        }
        Path target = entry.getFileName().toString().equals("SKILL.md")
                && entry.getParent().getFileName().toString().equals(name) ? entry.getParent() : entry;
        // Walk without following links; validate the entire package before deleting anything.
        List<Path> paths;
        try (Stream<Path> tree = Files.walk(target)) {
            paths = tree.sorted(Comparator.reverseOrder()).toList();
        }
        for (Path path : paths) {
            if (SkillPathPolicy.hasSymlinkComponent(path)
                    || (!Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    && !Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS))) {
                throw new IOException("Refusing to delete unsafe skill package path: " + path);
            }
        }
        for (Path path : paths) Files.delete(path);
        return ToolResult.success("Skill deleted: /" + name + "\n  Removed: " + target);
    }

    private Path findMutableSkill(JsonNode params, String name) throws IOException {
        Path projectRoot = workingDirectory.resolve(".kompile/skills");
        Path userRoot = KompileHome.homeDirectory().toPath().resolve("skills");
        if (params.has("project_scope")) {
            return SkillPathPolicy.existing(params.path("project_scope").asBoolean() ? projectRoot : userRoot, name);
        }
        Path project = SkillPathPolicy.existing(projectRoot, name);
        return project != null ? project : SkillPathPolicy.existing(userRoot, name);
    }

    private String resolveSkillWriteSource(JsonNode params, boolean projectScope) {
        if (projectScope) return null;
        String explicitSource = params.path("source").asText("").trim();
        if ("local".equalsIgnoreCase(explicitSource)) return null;
        if (!explicitSource.isEmpty() && !"all".equalsIgnoreCase(explicitSource)) return explicitSource;
        return HarnessSourceService.resolveDefaultWriteSource(
                KompileHome.homeDirectory().toPath(), HarnessComponent.SKILLS);
    }

    private static String buildSkillMarkdown(String name, String displayName, String description,
                                             String category, String tools, String modelHint,
                                             String promptTemplate) {
        StringBuilder content = new StringBuilder();
        content.append("---\n");
        content.append("name: ").append(name).append("\n");
        if (displayName != null && !displayName.isBlank() && !displayName.equals(name)) {
            content.append("display_name: ").append(displayName).append("\n");
        }
        content.append("description: ").append(description).append("\n");
        content.append("category: ").append(category).append("\n");
        if (tools != null && !tools.isBlank()) {
            content.append("tools: ").append(tools).append("\n");
        }
        if (modelHint != null && !modelHint.isBlank()) {
            content.append("model: ").append(modelHint).append("\n");
        }
        content.append("---\n");
        content.append(promptTemplate);
        return content.toString();
    }

    private ToolResult updateRemoteSkill(String sourceId, String name, JsonNode params) {
        try {
            HarnessSourceService svc = new HarnessSourceService(KompileHome.homeDirectory().toPath(), workingDirectory);
            String matchedPath = null;
            String existingRaw = null;
            for (String candidate : skillPathCandidates(name)) {
                try {
                    ObjectNode resp = svc.read(sourceId, HarnessComponent.SKILLS, candidate, 1, 5000);
                    matchedPath = candidate;
                    existingRaw = resp.path("content").asText("");
                    break;
                } catch (Exception ignored) { }
            }
            if (matchedPath == null) {
                return errorResult("Custom skill '" + name + "' not found in source '" + sourceId + "'.");
            }
            Path tmp = Files.createTempFile("kompile-remote-skill-", ".md");
            SkillConfig current;
            try {
                Files.writeString(tmp, existingRaw);
                current = new CustomSkillLoader(workingDirectory).parseSkillFile(tmp);
            } finally {
                Files.deleteIfExists(tmp);
            }
            String description = params.has("description") ? params.path("description").asText()
                    : (current != null ? current.getDescription() : "Custom skill");
            String category = params.has("category") ? params.path("category").asText()
                    : (current != null ? current.getCategory() : "custom");
            String displayName = params.has("display_name") ? params.path("display_name").asText()
                    : (current != null ? current.getDisplayName() : null);
            String promptTemplate = params.has("prompt_template") ? params.path("prompt_template").asText()
                    : (current != null ? current.getPromptTemplate() : "");
            String modelHint = params.has("model_hint") ? params.path("model_hint").asText()
                    : (current != null ? current.getModelHint() : null);
            String tools = params.has("tools") ? params.path("tools").asText(null)
                    : (current != null && current.getAllowedTools() != null && !current.getAllowedTools().isEmpty()
                    ? String.join(", ", current.getAllowedTools()) : null);
            String markdown = buildSkillMarkdown(name, displayName, description, category, tools, modelHint, promptTemplate);
            svc.write(sourceId, HarnessComponent.SKILLS, matchedPath, markdown);
            return ToolResult.success("Skill updated successfully:\n" +
                    "  Name: /" + name + "\n" +
                    "  Category: " + category + "\n" +
                    "  Description: " + description + "\n" +
                    "  Source: " + sourceId + "\n" +
                    "  Path: " + matchedPath);
        } catch (Exception e) {
            return errorResult(HarnessSourceService.offlineStorageGuidance(
                    HarnessComponent.SKILLS, sourceId, e.getMessage()));
        }
    }

    private ToolResult deleteRemoteSkill(String sourceId, String name) {
        try {
            HarnessSourceService svc = new HarnessSourceService(KompileHome.homeDirectory().toPath(), workingDirectory);
            Exception lastError = null;
            for (String candidate : skillPathCandidates(name)) {
                try {
                    ObjectNode resp = svc.deleteItem(sourceId, HarnessComponent.SKILLS, candidate);
                    if (resp.path("deleted").asBoolean(false)) {
                        return ToolResult.success("Skill deleted: /" + name + "\n  Removed from source: " + sourceId + " (" + candidate + ")");
                    }
                } catch (Exception e) {
                    lastError = e;
                }
            }
            if (lastError != null) {
                return errorResult(HarnessSourceService.offlineStorageGuidance(
                        HarnessComponent.SKILLS, sourceId, lastError.getMessage()));
            }
            return errorResult("Custom skill '" + name + "' not found in source '" + sourceId + "'.");
        } catch (Exception e) {
            return errorResult(HarnessSourceService.offlineStorageGuidance(
                    HarnessComponent.SKILLS, sourceId, e.getMessage()));
        }
    }

    private ToolResult generateMarkdown(JsonNode params) {
        SkillRegistry registry = loadRegistry();
        boolean compact = params.path("compact").asBoolean(false);

        String content;
        if (compact) {
            content = SkillsMarkdownGenerator.generateCompact(registry.all());
        } else {
            content = SkillsMarkdownGenerator.generate(registry.all());
        }

        if (content == null) {
            return errorResult("No skills available to generate markdown from.");
        }

        return ToolResult.success(content);
    }

    private ToolResult expandTemplate(JsonNode params) {
        String name = params.path("name").asText("");
        if (name.isBlank()) {
            return errorResult("Parameter 'name' is required for expand_template");
        }

        SkillRegistry registry = loadRegistry();
        SkillConfig skill = registry.get(name);
        if (skill == null) {
            return errorResult("Skill not found: " + name + ". Available: " + String.join(", ", registry.names()));
        }

        String args = params.path("args").asText("");
        String expanded = skill.expandTemplate(args);

        return ToolResult.success("Expanded template for /" + name + ":\n\n" + expanded);
    }

    private ToolResult scanProviderSkills(JsonNode params) {
        String sourceFilter = params.path("source").asText("").trim().toLowerCase();
        String query = params.path("query").asText("").trim().toLowerCase();

        List<ProviderSkillFile> matches = new ArrayList<>();
        for (ProviderSkillSpec spec : providerSkillSpecs()) {
            if (!sourceFilter.isEmpty() && !spec.source.equals(sourceFilter)) continue;
            for (Path file : collectProviderSkillFiles(spec)) {
                String content = readProviderSkillFile(file);
                if (content == null || content.isBlank()) continue;
                String name = skillNameFromPath(file);
                String haystack = (spec.source + " " + name + " " + file + " " + content).toLowerCase();
                if (!query.isEmpty() && !haystack.contains(query)) continue;
                matches.add(new ProviderSkillFile(spec.source, spec.label, workingDirectory.relativize(file), name, content));
            }
        }

        if (matches.isEmpty()) {
            String suffix = sourceFilter.isEmpty() ? "" : " for source=" + sourceFilter;
            return ToolResult.success("No provider skill files found" + suffix + " under " + workingDirectory);
        }

        matches.sort(Comparator.comparing((ProviderSkillFile f) -> f.source)
                .thenComparing(f -> f.path.toString()));
        StringBuilder sb = new StringBuilder();
        sb.append("Project provider skill scan: ").append(workingDirectory).append("\n\n");
        for (ProviderSkillFile match : matches) {
            sb.append("## ").append(match.source).append(" /").append(match.name)
                    .append(" - ").append(match.path).append("\n");
            sb.append(trimForScan(match.content, 12_000)).append("\n\n");
        }

        return ToolResult.success("skill_manager: scan_provider_skills " + matches.size() + " file(s)",
                sb.toString(),
                Map.of("count", matches.size(), "project", workingDirectory.toString()));
    }

    private List<ProviderSkillSpec> providerSkillSpecs() {
        return List.of(
                new ProviderSkillSpec("claude-code", "Claude Code", List.of(
                        ".claude/commands", ".claude/agents", ".claude/skills")),
                new ProviderSkillSpec("codex", "Codex", List.of(
                        ".codex/skills", ".codex/prompts", ".codex/commands")),
                new ProviderSkillSpec("gemini", "Gemini CLI", List.of(
                        ".gemini/commands", ".gemini/skills")),
                new ProviderSkillSpec("qwen", "Qwen Code", List.of(
                        ".qwen/commands", ".qwen/skills")),
                new ProviderSkillSpec("opencode", "OpenCode", List.of(
                        ".opencode/command", ".opencode/commands", ".opencode/skill", ".opencode/skills"))
        );
    }

    private List<Path> collectProviderSkillFiles(ProviderSkillSpec spec) {
        Set<Path> files = new LinkedHashSet<>();
        Path normalizedWorkDir = workingDirectory.toAbsolutePath().normalize();
        for (String rel : spec.paths) {
            Path candidate = normalizedWorkDir.resolve(rel).normalize();
            if (!candidate.startsWith(normalizedWorkDir)
                    || SkillPathPolicy.hasSymlinkComponent(candidate)) continue;
            if (Files.isRegularFile(candidate, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    && isProviderSkillFile(candidate)) {
                files.add(candidate);
            } else if (Files.isDirectory(candidate, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                try (Stream<Path> stream = Files.walk(candidate, 5)) {
                    stream.map(path -> path.toAbsolutePath().normalize())
                            .filter(path -> path.startsWith(candidate))
                            .filter(path -> !SkillPathPolicy.hasSymlinkComponent(path))
                            .filter(path -> Files.isRegularFile(
                                    path, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                            .filter(this::isProviderSkillFile)
                            .sorted()
                            .forEach(files::add);
                } catch (IOException ignored) {
                    // Ignore unreadable provider directories.
                }
            }
        }
        return new ArrayList<>(files);
    }

    private boolean isProviderSkillFile(Path file) {
        String name = file.getFileName().toString().toLowerCase();
        return name.endsWith(".md") || name.endsWith(".txt") || name.equals("skill.md");
    }

    private String readProviderSkillFile(Path file) {
        try {
            if (SkillPathPolicy.hasSymlinkComponent(file)
                    || !Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    || Files.size(file) > 200_000L) return null;
            try (var input = Files.newInputStream(file,
                    java.nio.file.StandardOpenOption.READ,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                return new String(input.readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            return null;
        }
    }

    private String skillNameFromPath(Path file) {
        String filename = file.getFileName().toString();
        String lower = filename.toLowerCase();
        if ("skill.md".equals(lower) && file.getParent() != null && file.getParent().getFileName() != null) {
            return file.getParent().getFileName().toString();
        }
        int dot = filename.lastIndexOf('.');
        return dot > 0 ? filename.substring(0, dot) : filename;
    }

    private String trimForScan(String content, int maxChars) {
        if (content.length() <= maxChars) return content;
        return content.substring(0, maxChars) + "\n\n... (truncated; source file is longer)";
    }

    private static class ProviderSkillSpec {
        final String source;
        final String label;
        final List<String> paths;

        ProviderSkillSpec(String source, String label, List<String> paths) {
            this.source = source;
            this.label = label;
            this.paths = paths;
        }
    }

    private static class ProviderSkillFile {
        final String source;
        final String label;
        final Path path;
        final String name;
        final String content;

        ProviderSkillFile(String source, String label, Path path, String name, String content) {
            this.source = source;
            this.label = label;
            this.path = path;
            this.name = name;
            this.content = content;
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private SkillRegistry loadRegistry() {
        SkillRegistry registry = new SkillRegistry();
        CustomSkillLoader loader = new CustomSkillLoader(workingDirectory);
        Map<String, SkillConfig> customSkills = loader.loadAll();
        for (SkillConfig skill : customSkills.values()) {
            registry.register(skill);
        }
        return registry;
    }

    private static ToolResult errorResult(String message) {
        return new ToolResult("Skill Manager Error", message, Map.of(), true);
    }
}
