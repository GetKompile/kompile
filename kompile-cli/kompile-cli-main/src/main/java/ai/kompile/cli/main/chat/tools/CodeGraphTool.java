/*
 * Copyright 2025 Kompile Inc.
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

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.codeindex.*;
import ai.kompile.project.KompileCodingProject;
import ai.kompile.project.KompileProjectManifest;
import ai.kompile.project.KompileProjectStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.ConnectException;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * CLI tool for building, searching, and navigating the code knowledge graph.
 * Wraps the /api/code-indexer/graph/* REST endpoints.
 * <p>
 * Uses the folder-local index unless an explicit server URL is supplied.
 * Explicit remote requests never fall back to a different local dataset.
 */
public class CodeGraphTool implements CliTool {

    // Directory-management actions keep the legacy raw-or-'default' project id.
    private static final Set<String> DIRECTORY_BOUND_ACTIONS = Set.of(
            "build", "add_directory", "remove_directory", "list_directories");

    // Actions unavailable on the remote code-graph API.
    private static final Set<String> LOCAL_ALWAYS_ACTIONS = Set.of(
            "impact", "ranked_search", "blended_search", "signatures", "health", "routing",
            "learn", "learning_config_get", "learning_config_update");

    // Read actions preceded by a throttled incremental refresh of the local index
    // ('health'/'stats'/'connectivity' intentionally unrefreshed).
    private static final Set<String> REFRESHABLE_ACTIONS = Set.of(
            "search", "symbol", "file", "impact", "ranked_search", "blended_search",
            "signatures", "routing");

    private final KompileBackendClient backend;
    private final ObjectMapper objectMapper;
    private final boolean remoteConfigured;

    public CodeGraphTool(String baseUrl, ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.backend = KompileBackendClient.getInstance();
        this.remoteConfigured = baseUrl != null && !baseUrl.isBlank();
        if (remoteConfigured) {
            backend.setBaseUrl(baseUrl);
        }
    }

    @Override
    public String id() { return "code_graph"; }

    @Override
    public String description() {
        return "Build and navigate a code knowledge graph. Actions: build, search, symbol, file, " +
                "impact (BFS blast radius — who is affected if a file changes), " +
                "ranked_search (multi-signal relevance ranking with intent detection and graph boost), " +
                "signatures (token-compressed file views — 70-95% reduction), " +
                "health (index quality score 0-100 with grade), " +
                "routing (classify files into fast/balanced/powerful complexity tiers), " +
                "stats, connectivity, add_directory, remove_directory, list_directories, " +
                "learn (explicit KGE/PSL/MEBN pass), learning_config_get, learning_config_update. " +
                "No explicit URL uses the folder-local index; explicit remote requests never fall back locally. " +
                "Analysis and learning actions are local-only.";
    }

    @Override
    public String compactHint() {
        return "Who depends on what - use BEFORE grepping for usages: action=impact file_paths=<a,b>; " +
                "symbol fqn=<X>; file file_path=<f>. project_id auto-resolves from the working directory.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectMapper om = JsonUtils.standardMapper();
        ObjectNode schema = om.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");

        ObjectNode action = props.putObject("action");
        action.put("type", "string");
        action.put("description", "Action: 'build', 'search', 'symbol', 'file', 'impact', " +
                "'ranked_search', 'signatures', 'health', 'routing', 'stats', 'connectivity', " +
                "'add_directory', 'remove_directory', 'list_directories', 'learn', " +
                "'learning_config_get', 'learning_config_update'");
        action.putArray("enum")
                .add("build").add("search").add("symbol").add("file").add("impact")
                .add("ranked_search").add("signatures").add("health").add("routing")
                .add("stats").add("connectivity").add("add_directory")
                .add("remove_directory").add("list_directories").add("learn")
                .add("learning_config_get").add("learning_config_update");

        ObjectNode configJson = props.putObject("config_json");
        configJson.put("type", "string");
        configJson.put("description", "Partial JSON object for action='learning_config_update'");

        ObjectNode dirPath = props.putObject("directory_path");
        dirPath.put("type", "string");
        dirPath.put("description", "Absolute path to directory (for action='build')");

        ObjectNode query = props.putObject("query");
        query.put("type", "string");
        query.put("description", "Search query (for action='search')");

        ObjectNode fqn = props.putObject("fqn");
        fqn.put("type", "string");
        fqn.put("description", "Fully-qualified name of symbol (for action='symbol')");

        ObjectNode filePath = props.putObject("file_path");
        filePath.put("type", "string");
        filePath.put("description", "File path (for action='file')");

        ObjectNode projectId = props.putObject("project_id");
        projectId.put("type", "string");
        projectId.put("description", "Project identifier (default: auto-resolved from " +
                "registration.json or indexed roots containing the cwd; directory-management " +
                "actions default to 'default')");

        ObjectNode autoRefresh = props.putObject("auto_refresh");
        autoRefresh.put("type", "boolean");
        autoRefresh.put("description", "Incrementally re-index changed files before local read " +
                "actions (default: true; throttled)");

        ObjectNode depth = props.putObject("depth");
        depth.put("type", "integer");
        depth.put("description", "Graph traversal depth (default: 2)");

        ObjectNode maxResults = props.putObject("max_results");
        maxResults.put("type", "integer");
        maxResults.put("description", "Maximum results to return (default: 20)");

        ObjectNode displayName = props.putObject("display_name");
        displayName.put("type", "string");
        displayName.put("description", "Display name for a directory (for add_directory)");

        ObjectNode includePatterns = props.putObject("include_patterns");
        includePatterns.put("type", "string");
        includePatterns.put("description", "Comma-separated include glob patterns, e.g. '*.java,*.py' (for add_directory)");

        ObjectNode excludePatterns = props.putObject("exclude_patterns");
        excludePatterns.put("type", "string");
        excludePatterns.put("description", "Comma-separated exclude glob patterns, e.g. '*.test.js,node_modules/**' (for add_directory)");

        ObjectNode dirDescription = props.putObject("description");
        dirDescription.put("type", "string");
        dirDescription.put("description", "Human-readable description of the directory contents (for add_directory)");

        ObjectNode tags = props.putObject("tags");
        tags.put("type", "string");
        tags.put("description", "Comma-separated tags for categorization, e.g. 'backend,java' (for add_directory)");

        ObjectNode filePaths = props.putObject("file_paths");
        filePaths.put("type", "string");
        filePaths.put("description", "Comma-separated file paths (relative to project root). " +
                "Used with action='impact' and 'signatures'.");

        ObjectNode topK = props.putObject("top_k");
        topK.put("type", "integer");
        topK.put("description", "Number of top results (default: 10). Used with action='ranked_search'.");

        ObjectNode maxDepthParam = props.putObject("max_depth");
        maxDepthParam.put("type", "integer");
        maxDepthParam.put("description", "Max BFS depth for impact analysis (default: 0 = unlimited).");

        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public String permissionKey() { return "code_graph"; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        context.checkPermission(permissionKey(), "Build/search code graph");

        String action = params.path("action").asText("build");

        // Default directory_path to current working directory if not specified
        String cwd = context.getWorkingDirectory().toAbsolutePath().toString();

        if (remoteConfigured && LOCAL_ALWAYS_ACTIONS.contains(action)) {
            return ToolResult.error("Action '" + action + "' is local-only and cannot operate on the " +
                    "explicitly configured remote dataset. Remove --url to use the folder-local index " +
                    "and learning configuration (a separate dataset).");
        }
        String projectId = resolveProjectId(action, params, context);

        if (!remoteConfigured) {
            String refreshNote = null;
            if (REFRESHABLE_ACTIONS.contains(action) && params.path("auto_refresh").asBoolean(true)) {
                refreshNote = BackgroundIndexService.getInstance()
                        .prepareForRead(new LocalCodeIndexer(), projectId, context.getWorkingDirectory());
            }
            ToolResult result = executeLocal(action, params, projectId, cwd, context);
            BackgroundIndexService.getInstance().noteIndexUsed(context.getWorkingDirectory(), projectId);
            CodeIndexState indexState = BackgroundIndexService.getInstance()
                    .stateForProject(projectId, context.getWorkingDirectory());
            return withBackend(result, "folder-local", refreshNote, indexState);
        }

        try {
            if (!backend.isAvailable("/api/code-indexer/graph/search")) {
                return ToolResult.error("The explicitly configured remote code graph service is unavailable. " +
                        "No local fallback was attempted. Remove --url to use the separate folder-local index.");
            }
            ToolResult result = switch (action) {
                case "build" -> doBuild(params, projectId, cwd);
                case "search" -> doSearch(params, projectId);
                case "symbol" -> doSymbol(params, projectId);
                case "file" -> doFile(params, projectId);
                case "stats" -> doStats(projectId);
                case "connectivity" -> doConnectivity(projectId);
                case "add_directory" -> doAddDirectory(params, projectId, cwd);
                case "remove_directory" -> doRemoveDirectory(params, projectId);
                case "list_directories" -> doListDirectories(projectId);
                default -> ToolResult.error("Unknown action: " + action +
                        ". Use 'build', 'search', 'symbol', 'file', 'impact', 'ranked_search', " +
                        "'signatures', 'health', 'routing', 'stats', 'connectivity', " +
                        "'add_directory', 'remove_directory', 'list_directories', 'learn', " +
                        "'learning_config_get', or 'learning_config_update'.");
            };
            return withBackend(result, "remote", null);
        } catch (ConnectException e) {
            return ToolResult.error("Explicit remote code graph connection failed; no local fallback: " + e.getMessage());
        } catch (java.net.http.HttpTimeoutException e) {
            return ToolResult.error("Explicit remote code graph timed out; no local fallback. Try a more specific query.");
        } catch (Exception e) {
            return ToolResult.error("Explicit remote code graph error; no local fallback: " + e.getMessage());
        }
    }

    private ToolResult withBackend(ToolResult result, String backendName, String refreshNote) {
        return withBackend(result, backendName, refreshNote, null);
    }

    private ToolResult withBackend(ToolResult result, String backendName, String refreshNote,
                                   CodeIndexState indexState) {
        Map<String, Object> metadata = new java.util.LinkedHashMap<>(result.getMetadata());
        metadata.put("backend", backendName);
        if (indexState != null) {
            metadata.putAll(indexState.metadataMap());
        }
        String output = "[backend: " + backendName + "]\n" + result.getOutput();
        if (refreshNote != null && !refreshNote.isBlank()) {
            output += "\n" + refreshNote;
        }
        return new ToolResult(result.getTitle(), output, metadata, result.isError());
    }

    /**
     * Resolve the effective project id. Query actions use
     * {@link ProjectIdResolver} (registration → indexed root → cwd name);
     * directory-management actions keep their legacy raw-or-'default'
     * behavior. Backend availability does not change project identity.
     */
    private String resolveProjectId(String action, JsonNode params, ToolContext context) {
        String raw = params.path("project_id").asText("");
        if ("build".equals(action) || "add_directory".equals(action)) {
            String directory = params.path("directory_path").asText("");
            Path root = directory.isBlank()
                    ? context.getWorkingDirectory() : Path.of(directory).toAbsolutePath();
            return ProjectIdResolver.resolve(raw, root).projectId();
        }
        if (DIRECTORY_BOUND_ACTIONS.contains(action)) {
            return raw.isEmpty() ? "default" : raw;
        }
        ProjectIdResolver.Resolution resolution =
                ProjectIdResolver.resolve(raw, context.getWorkingDirectory());
        return resolution.projectId();
    }

    private ToolResult doBuild(JsonNode params, String projectId, String cwd) throws Exception {
        String dirPath = params.path("directory_path").asText("");
        if (dirPath.isEmpty()) dirPath = cwd;

        ObjectNode request = objectMapper.createObjectNode();
        request.put("projectId", projectId);
        request.put("directoryPath", dirPath);

        HttpResponse<String> response = backend.post(
                "/api/code-indexer/graph/build",
                objectMapper.writeValueAsString(request),
                Duration.ofSeconds(600));

        if (response.statusCode() != 200) {
            return ToolResult.error("Graph build failed (HTTP " + response.statusCode() + "): " + response.body());
        }

        JsonNode result = objectMapper.readTree(response.body());
        StringBuilder sb = new StringBuilder();
        sb.append("Code graph built successfully\n\n");
        sb.append("- **Project**: ").append(result.path("projectId").asText()).append("\n");
        sb.append("- **Root**: ").append(result.path("rootPath").asText()).append("\n");
        sb.append("- **Files processed**: ").append(result.path("filesProcessed").asInt()).append("\n");
        sb.append("- **Entities found**: ").append(result.path("entitiesFound").asInt()).append("\n");
        sb.append("- **Relations created**: ").append(result.path("relationsCreated").asInt()).append("\n");
        sb.append("- **Folder-local graph**: not updated by the managed code-graph build endpoint; ")
                .append("use local_code_index action='index' when folder-local graph_search is required\n");
        if (result.has("connectivityEdgesAdded")) {
            sb.append("- **Connectivity edges added**: ").append(result.path("connectivityEdgesAdded").asInt()).append("\n");
        }
        if (result.path("errors").asInt() > 0) {
            sb.append("- **Errors**: ").append(result.path("errors").asInt()).append("\n");
        }

        return ToolResult.success("graph_build: " + dirPath, sb.toString());
    }

    private ToolResult doSearch(JsonNode params, String projectId) throws Exception {
        String query = params.path("query").asText("");
        if (query.isEmpty()) return ToolResult.error("query is required for search");
        int maxResults = params.path("max_results").asInt(20);

        String apiPath = "/api/code-indexer/graph/search?projectId=" + enc(projectId) +
                "&query=" + enc(query) + "&maxResults=" + maxResults;

        HttpResponse<String> response = backend.get(apiPath, Duration.ofSeconds(30));

        if (response.statusCode() != 200) {
            return ToolResult.error("Graph search failed: " + response.body());
        }

        JsonNode result = objectMapper.readTree(response.body());
        StringBuilder sb = new StringBuilder();
        sb.append("Graph search: \"").append(query).append("\"\n\n");

        JsonNode codeEntities = result.path("codeEntities");
        if (codeEntities.isArray() && !codeEntities.isEmpty()) {
            sb.append("### Code Entities\n");
            int i = 0;
            for (JsonNode e : codeEntities) {
                i++;
                sb.append(i).append(". [").append(e.path("entityType").asText().toLowerCase())
                        .append("] **").append(e.path("name").asText()).append("**");
                String sig = e.path("signature").asText("");
                if (!sig.isEmpty()) sb.append(" — `").append(sig).append("`");
                sb.append("\n   ").append(e.path("filePath").asText(""));
                int line = e.path("startLine").asInt(0);
                if (line > 0) sb.append(":").append(line);
                sb.append("\n\n");
            }
        }

        JsonNode graphNodes = result.path("graphNodes");
        if (graphNodes.isArray() && !graphNodes.isEmpty()) {
            sb.append("### Graph Nodes\n");
            int i = 0;
            for (JsonNode n : graphNodes) {
                i++;
                sb.append(i).append(". [").append(n.path("nodeType").asText().toLowerCase())
                        .append("] **").append(n.path("title").asText()).append("**\n");
                String desc = n.path("description").asText("");
                if (!desc.isEmpty()) sb.append("   ").append(desc).append("\n");
                sb.append("\n");
            }
        }

        return ToolResult.success("graph_search: " + query, sb.toString());
    }

    private ToolResult doSymbol(JsonNode params, String projectId) throws Exception {
        String fqn = params.path("fqn").asText("");
        if (fqn.isEmpty()) return ToolResult.error("fqn is required for symbol action");
        int depth = params.path("depth").asInt(2);

        String apiPath = "/api/code-indexer/graph/symbol?projectId=" + enc(projectId) +
                "&fqn=" + enc(fqn) + "&depth=" + depth;

        HttpResponse<String> response = backend.get(apiPath, Duration.ofSeconds(30));

        if (response.statusCode() != 200) {
            return ToolResult.error("Symbol graph failed: " + response.body());
        }

        JsonNode result = objectMapper.readTree(response.body());
        return formatVisualization("Symbol: " + fqn, result);
    }

    private ToolResult doFile(JsonNode params, String projectId) throws Exception {
        String filePath = params.path("file_path").asText("");
        if (filePath.isEmpty()) return ToolResult.error("file_path is required for file action");

        String apiPath = "/api/code-indexer/graph/file?projectId=" + enc(projectId) +
                "&filePath=" + enc(filePath);

        HttpResponse<String> response = backend.get(apiPath, Duration.ofSeconds(30));

        if (response.statusCode() != 200) {
            return ToolResult.error("File graph failed: " + response.body());
        }

        JsonNode result = objectMapper.readTree(response.body());
        return formatVisualization("File: " + filePath, result);
    }

    private ToolResult doStats(String projectId) throws Exception {
        HttpResponse<String> response = backend.get(
                "/api/code-indexer/graph/statistics?projectId=" + enc(projectId),
                Duration.ofSeconds(10));

        if (response.statusCode() != 200) {
            return ToolResult.error("Graph stats failed: " + response.body());
        }

        JsonNode result = objectMapper.readTree(response.body());
        StringBuilder sb = new StringBuilder();
        sb.append("Code Graph Statistics (project: ").append(projectId).append(")\n\n");

        JsonNode codeStats = result.path("codeIndexer");
        if (codeStats.isObject()) {
            sb.append("### Code Entities\n");
            sb.append("- Total: ").append(codeStats.path("totalEntities").asLong()).append("\n");
            JsonNode byType = codeStats.path("byType");
            if (byType.isObject()) {
                byType.fields().forEachRemaining(e ->
                        sb.append("  - ").append(e.getKey()).append(": ").append(e.getValue().asLong()).append("\n"));
            }
            sb.append("\n");
        }

        JsonNode graphStats = result.path("knowledgeGraph");
        if (graphStats.isObject()) {
            sb.append("### Knowledge Graph\n");
            sb.append("- Nodes: ").append(graphStats.path("totalNodes").asLong()).append("\n");
            sb.append("- Edges: ").append(graphStats.path("totalEdges").asLong()).append("\n");
            sb.append("  - Hierarchical: ").append(graphStats.path("edges_hierarchical").asLong()).append("\n");
            sb.append("  - Cross-source: ").append(graphStats.path("edges_cross_source").asLong()).append("\n");
            sb.append("  - User-defined: ").append(graphStats.path("edges_user_defined").asLong()).append("\n");
            sb.append("  - Shared-entity: ").append(graphStats.path("edges_shared_entity").asLong()).append("\n");
            sb.append("\n");
        }

        JsonNode dirs = result.path("directories");
        if (dirs.isArray() && !dirs.isEmpty()) {
            sb.append("### Indexed Directories\n");
            for (JsonNode d : dirs) {
                sb.append("- ").append(d.path("path").asText())
                        .append(" (").append(d.path("filesIndexed").asInt()).append(" files, ")
                        .append(d.path("entitiesFound").asInt()).append(" entities)\n");
            }
        }

        return ToolResult.success("graph_stats: " + projectId, sb.toString());
    }

    private ToolResult doConnectivity(String projectId) throws Exception {
        HttpResponse<String> response = backend.post(
                "/api/code-indexer/graph/ensure-connectivity?projectId=" + enc(projectId),
                null,
                Duration.ofSeconds(120));

        if (response.statusCode() != 200) {
            return ToolResult.error("Connectivity check failed: " + response.body());
        }

        JsonNode result = objectMapper.readTree(response.body());
        int added = result.path("edgesAdded").asInt(0);
        return ToolResult.success("connectivity: " + projectId,
                "Connectivity check complete. Edges added: " + added);
    }

    private ToolResult doAddDirectory(JsonNode params, String projectId, String cwd) throws Exception {
        String dirPath = params.path("directory_path").asText("");
        if (dirPath.isEmpty()) dirPath = cwd;

        ObjectNode request = objectMapper.createObjectNode();
        request.put("projectId", projectId);
        request.put("path", dirPath);

        String displayName = params.path("display_name").asText("");
        if (!displayName.isEmpty()) request.put("displayName", displayName);

        String includePatterns = params.path("include_patterns").asText("");
        if (!includePatterns.isEmpty()) request.put("includePatterns", includePatterns);

        String excludePatterns = params.path("exclude_patterns").asText("");
        if (!excludePatterns.isEmpty()) request.put("excludePatterns", excludePatterns);

        String description = params.path("description").asText("");
        if (!description.isEmpty()) request.put("description", description);

        String tags = params.path("tags").asText("");
        if (!tags.isEmpty()) request.put("tags", tags);

        HttpResponse<String> response = backend.post(
                "/api/code-indexer/directories",
                objectMapper.writeValueAsString(request),
                Duration.ofSeconds(30));

        if (response.statusCode() != 200) {
            return ToolResult.error("Add directory failed (HTTP " + response.statusCode() + "): " + response.body());
        }

        JsonNode result = objectMapper.readTree(response.body());
        StringBuilder sb = new StringBuilder();
        sb.append("Directory added for indexing\n\n");
        sb.append("- **Path**: ").append(result.path("absolutePath").asText()).append("\n");
        sb.append("- **Display Name**: ").append(result.path("displayName").asText()).append("\n");
        sb.append("- **Status**: ").append(result.path("status").asText()).append("\n");
        String desc = result.path("description").asText("");
        if (!desc.isEmpty()) sb.append("- **Description**: ").append(desc).append("\n");
        String t = result.path("tags").asText("");
        if (!t.isEmpty()) sb.append("- **Tags**: ").append(t).append("\n");
        String incl = result.path("includePatterns").asText("");
        if (!incl.isEmpty()) sb.append("- **Include**: ").append(incl).append("\n");
        String excl = result.path("excludePatterns").asText("");
        if (!excl.isEmpty()) sb.append("- **Exclude**: ").append(excl).append("\n");

        return ToolResult.success("add_directory: " + dirPath, sb.toString());
    }

    private ToolResult doRemoveDirectory(JsonNode params, String projectId) throws Exception {
        String dirPath = params.path("directory_path").asText("");
        if (dirPath.isEmpty()) return ToolResult.error("directory_path is required for remove_directory");

        HttpResponse<String> response = backend.delete(
                "/api/code-indexer/directories?projectId=" + enc(projectId) + "&path=" + enc(dirPath),
                Duration.ofSeconds(30));

        if (response.statusCode() != 200) {
            return ToolResult.error("Remove directory failed (HTTP " + response.statusCode() + "): " + response.body());
        }

        return ToolResult.success("remove_directory: " + dirPath, "Directory removed: " + dirPath);
    }

    private ToolResult doListDirectories(String projectId) throws Exception {
        HttpResponse<String> response = backend.get(
                "/api/code-indexer/directories?projectId=" + enc(projectId),
                Duration.ofSeconds(10));

        if (response.statusCode() != 200) {
            return ToolResult.error("List directories failed: " + response.body());
        }

        JsonNode dirs = objectMapper.readTree(response.body());
        if (!dirs.isArray() || dirs.isEmpty()) {
            return ToolResult.success("list_directories: " + projectId,
                    "No directories tracked for project \"" + projectId + "\".");
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Tracked directories for project \"").append(projectId).append("\" (")
                .append(dirs.size()).append(")\n\n");

        for (JsonNode d : dirs) {
            String name = d.path("displayName").asText(d.path("absolutePath").asText("?"));
            String path = d.path("absolutePath").asText("");
            String status = d.path("status").asText("UNKNOWN");
            int files = d.path("filesIndexed").asInt(0);
            int entities = d.path("entitiesFound").asInt(0);
            int relations = d.path("relationsCreated").asInt(0);

            sb.append("### ").append(name).append("\n");
            sb.append("- **Path**: ").append(path).append("\n");
            sb.append("- **Status**: ").append(status).append("\n");
            sb.append("- **Files**: ").append(files)
                    .append(" | **Entities**: ").append(entities)
                    .append(" | **Relations**: ").append(relations).append("\n");

            String lastIndexed = d.path("lastIndexedAt").asText("");
            if (!lastIndexed.isEmpty()) sb.append("- **Last indexed**: ").append(lastIndexed).append("\n");

            String desc = d.path("description").asText("");
            if (!desc.isEmpty()) sb.append("- **Description**: ").append(desc).append("\n");

            String tags = d.path("tags").asText("");
            if (!tags.isEmpty()) sb.append("- **Tags**: ").append(tags).append("\n");

            String incl = d.path("includePatterns").asText("");
            if (!incl.isEmpty()) sb.append("- **Include**: ").append(incl).append("\n");

            String excl = d.path("excludePatterns").asText("");
            if (!excl.isEmpty()) sb.append("- **Exclude**: ").append(excl).append("\n");

            sb.append("\n");
        }

        return ToolResult.success("list_directories: " + projectId, sb.toString());
    }

    private ToolResult formatVisualization(String title, JsonNode data) {
        StringBuilder sb = new StringBuilder();
        sb.append(title).append("\n\n");

        JsonNode nodes = data.path("nodes");
        JsonNode edges = data.path("edges");
        JsonNode metadata = data.path("metadata");

        if (metadata.isObject()) {
            sb.append("Nodes: ").append(metadata.path("nodeCount").asInt())
                    .append(", Edges: ").append(metadata.path("edgeCount").asInt()).append("\n\n");
        }

        if (nodes.isArray() && !nodes.isEmpty()) {
            sb.append("### Nodes\n");
            for (JsonNode n : nodes) {
                sb.append("- [").append(n.path("type").asText().toLowerCase()).append("] ")
                        .append(n.path("title").asText());
                String desc = n.path("description").asText("");
                if (!desc.isEmpty() && desc.length() < 100) {
                    sb.append(" — ").append(desc);
                }
                sb.append("\n");
            }
            sb.append("\n");
        }

        if (edges.isArray() && !edges.isEmpty()) {
            sb.append("### Edges\n");
            for (JsonNode e : edges) {
                sb.append("- ").append(e.path("source").asText())
                        .append(" —[").append(e.path("type").asText().toLowerCase());
                String label = e.path("label").asText("");
                if (!label.isEmpty()) sb.append(": ").append(label);
                sb.append("]→ ").append(e.path("target").asText()).append("\n");
            }
        }

        return ToolResult.success(title, sb.toString());
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /**
     * Execute against the local code index (no server required).
     * Supports build, search, and stats actions locally.
     */
    private ToolResult executeLocal(String action, JsonNode params, String projectId, String cwd, ToolContext context) {
        try {
            LocalCodeIndexer localIndexer =
                    new LocalCodeIndexer();

            return switch (action) {
                case "build", "add_directory" -> {
                    String requestedDir = params.path("directory_path").asText("");
                    if (requestedDir.isEmpty()) requestedDir = cwd;
                    Path requested = Path.of(requestedDir).toAbsolutePath();
                    Path root = ProjectIdResolver.indexRoot(projectId, requested);
                    LocalCodeIndexer.IndexResult result =
                            localIndexer.index(root, projectId,
                                    params.path("include_patterns").asText(null),
                                    params.path("exclude_patterns").asText(null),
                                    ProgressPrintStream.from(context));
                    LocalCodeKGraphPublisher.ProjectionResult projection =
                            LocalCodeKGraphPublisher.publish(root, projectId,
                                    params.path("include_patterns").asText(null),
                                    params.path("exclude_patterns").asText(null));
                    StringBuilder sb = new StringBuilder();
                    sb.append("Codebase indexed locally with graph\n\n");
                    sb.append("- **Project**: ").append(result.projectId()).append("\n");
                    sb.append("- **Root**: ").append(result.rootPath()).append("\n");
                    if (!root.equals(requested)) {
                        sb.append("- **Indexed the project root**: ").append(requested)
                                .append(" is part of project '").append(projectId)
                                .append("', whose index covers ").append(root).append("\n");
                    }
                    sb.append("- **Files processed**: ").append(result.filesProcessed()).append("\n");
                    sb.append("- **Entities found**: ").append(result.entitiesFound()).append("\n");
                    if (projection.published()) {
                        sb.append("- **Knowledge base**: ").append(projection.knowledgeBaseId()).append("\n");
                        sb.append("- **KGraph**: ").append(projection.graphPath()).append("\n");
                    } else {
                        sb.append("- **KGraph**: not published — ").append(projection.skippedReason()).append("\n");
                    }
                    if (result.errors() > 0) sb.append("- **Errors**: ").append(result.errors()).append("\n");

                    // Report relation counts from the graph
                    try (IndexDatabase gdb =
                             IndexDatabase.openReadOnly(
                                     LocalCodeIndexer.getIndexDir(projectId))) {
                        Map<String, Object> gStats = gdb.getGraphStats();
                        sb.append("- **Relations**: ").append(gStats.getOrDefault("totalRelations", 0)).append("\n");
                        @SuppressWarnings("unchecked")
                        Map<String, Integer> byType = (Map<String, Integer>) gStats.get("relationsByType");
                        if (byType != null && !byType.isEmpty()) {
                            byType.forEach((type, count) ->
                                    sb.append("  - ").append(type).append(": ").append(count).append("\n"));
                        }
                    } catch (Exception ignored) {}

                    if (!result.languageCounts().isEmpty()) {
                        sb.append("\nLanguages:\n");
                        result.languageCounts().forEach((lang, count) ->
                                sb.append("  - ").append(lang).append(": ").append(count).append("\n"));
                    }
                    Map<String, Object> data = new java.util.HashMap<>();
                    data.put("projectId", projectId);
                    data.put("filesProcessed", result.filesProcessed());
                    if (projection.published()) {
                        // Opt-in learning pass (KGE + PSL/MEBN) over the projected
                        // graph so ask_graph_* tools fuse real signals on code.
                        String learningStatus = runLearningIfTriggered(
                                root, projection.graphPath(), "build", sb);
                        data.put("knowledgeBase", projection.knowledgeBaseId());
                        data.put("graphPath", projection.graphPath().toString());
                        data.put("learningStatus", learningStatus);
                    } else {
                        data.put("kgraphSkipped", projection.skippedReason());
                    }
                    yield ToolResult.success("code_index: " + root, sb.toString(), data);
                }
                case "search" -> {
                    String query = params.path("query").asText("");
                    if (query.isEmpty()) yield ToolResult.error("query is required");
                    String entityType = params.path("entity_type").asText("");
                    int maxResults = params.path("max_results").asInt(10);
                    List<Map<String, Object>> results =
                            localIndexer.search(projectId, query,
                                    entityType.isEmpty() ? null : entityType, maxResults);
                    if (results.isEmpty()) {
                        yield ToolResult.success("No results for: " + query);
                    }
                    StringBuilder sb = new StringBuilder();
                    sb.append("Local search results for \"").append(query).append("\" (")
                            .append(results.size()).append(" results)\n\n");
                    int idx = 0;
                    for (Map<String, Object> entity : results) {
                        idx++;
                        sb.append(idx).append(". [").append(entity.getOrDefault("entityType", "?"))
                                .append("] **").append(entity.getOrDefault("name", "?")).append("**");
                        Object sig = entity.get("signature");
                        if (sig != null) sb.append(" — `").append(sig).append("`");
                        sb.append("\n   ").append(entity.getOrDefault("filePath", ""));
                        Object startLine = entity.get("startLine");
                        if (startLine != null) sb.append(":").append(startLine);
                        sb.append("\n\n");
                    }
                    yield ToolResult.success("code_search: " + query, sb.toString(),
                            Map.of("query", query, "resultCount", results.size()));
                }
                case "stats" -> {
                    Map<String, Object> stats = localIndexer.getStats(projectId);
                    StringBuilder sb = new StringBuilder();
                    sb.append("Local index stats for: ").append(projectId).append("\n\n");
                    sb.append("- **Root**: ").append(stats.getOrDefault("rootPath", "?")).append("\n");
                    sb.append("- **Files**: ").append(stats.getOrDefault("filesProcessed", "?")).append("\n");
                    sb.append("- **Entities**: ").append(stats.getOrDefault("entitiesFound", "?")).append("\n");
                    sb.append("- **Indexed at**: ").append(stats.getOrDefault("indexedAt", "?")).append("\n");

                    // Graph stats
                    @SuppressWarnings("unchecked")
                    Map<String, Object> graphStats = (Map<String, Object>) stats.get("graphStats");
                    if (graphStats != null) {
                        sb.append("\n### Graph Relations\n");
                        sb.append("- **Total relations**: ").append(graphStats.getOrDefault("totalRelations", 0)).append("\n");
                        @SuppressWarnings("unchecked")
                        Map<String, Integer> byType = (Map<String, Integer>) graphStats.get("relationsByType");
                        if (byType != null && !byType.isEmpty()) {
                            byType.forEach((type, count) ->
                                    sb.append("  - ").append(type).append(": ").append(count).append("\n"));
                        }
                    }

                    yield ToolResult.success("code_stats: " + projectId, sb.toString());
                }
                case "list_directories" -> {
                    List<Map<String, Object>> projects = localIndexer.listProjects();
                    if (projects.isEmpty()) {
                        yield ToolResult.success("No locally indexed projects. Use action='build' to create one.");
                    }
                    StringBuilder sb = new StringBuilder("Locally indexed projects:\n\n");
                    for (Map<String, Object> meta : projects) {
                        sb.append("- **").append(meta.getOrDefault("projectId", "?")).append("**")
                                .append(" — ").append(meta.getOrDefault("rootPath", "?"))
                                .append(" (").append(meta.getOrDefault("entitiesFound", "?")).append(" entities)\n");
                    }
                    yield ToolResult.success("local_projects", sb.toString());
                }
                case "symbol" -> {
                    String fqn = params.path("fqn").asText("");
                    if (fqn.isEmpty()) yield ToolResult.error("fqn is required for symbol action");
                    int depth = params.path("depth").asInt(2);

                    Path indexDir = LocalCodeIndexer.getIndexDir(projectId);
                    if (!Files.exists(indexDir.resolve("index.db"))) {
                        yield ToolResult.error("No index found for project '" + projectId +
                                "'. Run action='build' first.");
                    }

                    try (IndexDatabase db =
                             IndexDatabase.openReadOnly(indexDir)) {
                        Map<String, Object> graph = db.getSymbolGraph(fqn, depth);

                        @SuppressWarnings("unchecked")
                        Map<String, Object> entity = (Map<String, Object>) graph.get("entity");
                        @SuppressWarnings("unchecked")
                        List<Map<String, Object>> nodes =
                                (List<Map<String, Object>>) graph.get("nodes");
                        @SuppressWarnings("unchecked")
                        List<Map<String, Object>> edges =
                                (List<Map<String, Object>>) graph.get("edges");
                        @SuppressWarnings("unchecked")
                        Map<String, Object> metadata = (Map<String, Object>) graph.get("metadata");

                        StringBuilder sb = new StringBuilder();
                        sb.append("Symbol graph: ").append(fqn).append("\n\n");

                        if (entity != null) {
                            sb.append("### Focal Entity\n");
                            sb.append("- **Name**: ").append(entity.getOrDefault("name", "?")).append("\n");
                            sb.append("- **Type**: ").append(entity.getOrDefault("entityType", "?")).append("\n");
                            sb.append("- **FQN**: ").append(entity.getOrDefault("fullyQualifiedName", "?")).append("\n");
                            sb.append("- **File**: ").append(entity.getOrDefault("filePath", "?"));
                            Object sl = entity.get("startLine");
                            if (sl != null) sb.append(":").append(sl);
                            sb.append("\n");
                            Object sig = entity.get("signature");
                            if (sig != null) sb.append("- **Signature**: `").append(sig).append("`\n");
                            sb.append("\n");
                        } else {
                            sb.append("Entity not found for FQN: ").append(fqn).append("\n\n");
                        }

                        if (metadata != null) {
                            sb.append("Nodes: ").append(metadata.getOrDefault("nodeCount", 0))
                                    .append(", Edges: ").append(metadata.getOrDefault("edgeCount", 0)).append("\n\n");
                        }

                        if (nodes != null && !nodes.isEmpty()) {
                            sb.append("### Connected Nodes\n");
                            int count = 0;
                            for (Map<String, Object> n : nodes) {
                                if (++count > 50) {
                                    sb.append("... and ").append(nodes.size() - 50).append(" more\n");
                                    break;
                                }
                                sb.append("- [").append(n.getOrDefault("entityType", "?"))
                                        .append("] **").append(n.getOrDefault("name", "?")).append("**");
                                Object nSig = n.get("signature");
                                if (nSig != null) sb.append(" — `").append(nSig).append("`");
                                sb.append("\n  ").append(n.getOrDefault("filePath", ""));
                                Object nLine = n.get("startLine");
                                if (nLine != null) sb.append(":").append(nLine);
                                sb.append("\n");
                            }
                            sb.append("\n");
                        }

                        if (edges != null && !edges.isEmpty()) {
                            sb.append("### Edges\n");
                            int count = 0;
                            for (Map<String, Object> e : edges) {
                                if (++count > 50) {
                                    sb.append("... and ").append(edges.size() - 50).append(" more\n");
                                    break;
                                }
                                sb.append("- ").append(e.getOrDefault("sourceFqn", "?"))
                                        .append(" —[").append(e.getOrDefault("relationType", "?"))
                                        .append("]→ ").append(e.getOrDefault("targetFqn",
                                                e.getOrDefault("targetName", "?"))).append("\n");
                            }
                        }

                        yield ToolResult.success("symbol_graph: " + fqn, sb.toString());
                    } catch (java.sql.SQLException e) {
                        yield ToolResult.error("Local symbol graph error: " + e.getMessage());
                    }
                }
                case "file" -> {
                    String filePath = params.path("file_path").asText("");
                    if (filePath.isEmpty()) yield ToolResult.error("file_path is required for file action");

                    Path indexDir = LocalCodeIndexer.getIndexDir(projectId);
                    if (!Files.exists(indexDir.resolve("index.db"))) {
                        yield ToolResult.error("No index found for project '" + projectId +
                                "'. Run action='build' first.");
                    }

                    try (IndexDatabase db =
                             IndexDatabase.openReadOnly(indexDir)) {
                        Map<String, Object> graph = db.getFileGraph(filePath);

                        @SuppressWarnings("unchecked")
                        List<Map<String, Object>> entities =
                                (List<Map<String, Object>>) graph.get("entities");
                        @SuppressWarnings("unchecked")
                        List<Map<String, Object>> outRels =
                                (List<Map<String, Object>>) graph.get("outgoingRelations");
                        @SuppressWarnings("unchecked")
                        List<Map<String, Object>> inRels =
                                (List<Map<String, Object>>) graph.get("incomingRelations");

                        StringBuilder sb = new StringBuilder();
                        sb.append("File graph: ").append(filePath).append("\n\n");
                        sb.append("Entities: ").append(graph.getOrDefault("entityCount", 0)).append("\n\n");

                        if (entities != null && !entities.isEmpty()) {
                            sb.append("### Entities\n");
                            for (Map<String, Object> ent : entities) {
                                String type = (String) ent.getOrDefault("entityType", "?");
                                if ("FILE".equals(type) || "IMPORT".equals(type) || "PACKAGE".equals(type)) continue;
                                sb.append("- [").append(type).append("] **")
                                        .append(ent.getOrDefault("name", "?")).append("**");
                                Object sig = ent.get("signature");
                                if (sig != null) sb.append(" — `").append(sig).append("`");
                                Object sl = ent.get("startLine");
                                if (sl != null) sb.append(" (line ").append(sl).append(")");
                                sb.append("\n");
                            }
                            sb.append("\n");
                        }

                        if (outRels != null && !outRels.isEmpty()) {
                            sb.append("### Outgoing Relations (").append(outRels.size()).append(")\n");
                            int count = 0;
                            for (Map<String, Object> r : outRels) {
                                String type = (String) r.getOrDefault("relationType", "?");
                                if ("CONTAINS".equals(type) || "IMPORTS".equals(type)) continue;
                                if (++count > 30) {
                                    sb.append("... and more\n");
                                    break;
                                }
                                sb.append("- ").append(r.getOrDefault("sourceFqn", "?"))
                                        .append(" —[").append(type)
                                        .append("]→ ").append(r.getOrDefault("targetFqn",
                                                r.getOrDefault("targetName", "?"))).append("\n");
                            }
                            sb.append("\n");
                        }

                        if (inRels != null && !inRels.isEmpty()) {
                            sb.append("### Incoming Relations (").append(inRels.size()).append(")\n");
                            int count = 0;
                            for (Map<String, Object> r : inRels) {
                                if (++count > 30) {
                                    sb.append("... and more\n");
                                    break;
                                }
                                sb.append("- ").append(r.getOrDefault("sourceFqn", "?"))
                                        .append(" —[").append(r.getOrDefault("relationType", "?"))
                                        .append("]→ ").append(r.getOrDefault("targetFqn",
                                                r.getOrDefault("targetName", "?"))).append("\n");
                            }
                        }

                        yield ToolResult.success("file_graph: " + filePath, sb.toString());
                    } catch (java.sql.SQLException e) {
                        yield ToolResult.error("Local file graph error: " + e.getMessage());
                    }
                }
                case "connectivity" -> {
                    Path indexDir = LocalCodeIndexer.getIndexDir(projectId);
                    if (!Files.exists(indexDir.resolve("index.db"))) {
                        yield ToolResult.error("No index found for project '" + projectId +
                                "'. Run action='build' first.");
                    }

                    try (IndexDatabase db =
                             IndexDatabase.open(indexDir)) {
                        db.beginTransaction();
                        int resolved = db.ensureConnectivity();
                        db.commit();
                        yield ToolResult.success("connectivity: " + projectId,
                                "Local connectivity pass complete. " + resolved + " target FQNs resolved.");
                    } catch (java.sql.SQLException e) {
                        yield ToolResult.error("Local connectivity error: " + e.getMessage());
                    }
                }
                case "impact" -> doImpactLocal(params, projectId, cwd);
                case "ranked_search" -> doRankedSearchLocal(params, projectId, cwd);
                case "blended_search" -> doBlendedSearchLocal(params, projectId, cwd);
                case "signatures" -> doSignaturesLocal(params, projectId, cwd);
                case "health" -> doHealthLocal(params, projectId, cwd);
                case "routing" -> doRoutingLocal(params, projectId, cwd);
                case "learn" -> doLearnLocal(params, projectId, cwd);
                case "learning_config_get" -> doLearningConfigGet(cwd);
                case "learning_config_update" -> doLearningConfigUpdate(params, cwd);
                case "remove_directory" -> doRemoveDirectoryLocal(params, projectId);
                default -> ToolResult.error("Unknown action: '" + action + "'. " +
                        "Supported local actions: build, search, ranked_search, blended_search, signatures, " +
                        "impact, health, routing, stats, list_directories, symbol, file, connectivity, learn, " +
                        "learning_config_get, learning_config_update.");
            };
        } catch (Exception e) {
            return ToolResult.error("Local code index error: " + e.getMessage());
        }
    }

    /**
     * Run the opt-in learning pass (KGE + PSL/MEBN) over the projected code
     * graph when the user config triggers on the given trigger point.
     * Appends a learned-layers section to {@code sb}; never fails the build —
     * learning problems degrade to a warning line in the tool result.
     */
    private String runLearningIfTriggered(
            Path projectRoot, Path graphPath, String trigger, StringBuilder sb) {
        CodeGraphReasoningConfig config = CodeGraphReasoningConfig.loadEffective(projectRoot);
        if (!config.triggersOn(trigger)) {
            return "DISABLED";
        }
        Optional<CodeGraphLearningProvider> provider = CodeGraphLearningProvider.load();
        if (provider.isEmpty()) {
            sb.append("\nLearning (hybrid reasoner):\n")
              .append("  - **Status**: UNAVAILABLE\n")
              .append("  - **Reason**: Local learning runtime is not installed. ")
              .append("Run `kompile install local-runtime` for local KGE/PSL/MEBN learning, ")
              .append("or connect to a Kompile server with `--url <server>`.\n");
            return "UNAVAILABLE";
        }
        try {
            CodeGraphLearningProvider.LearningSummary summary =
                    provider.get().runAutomatic(graphPath, config, "local_code_index");
            appendLearningSummary(sb, summary, config);
            return summary.status();
        } catch (Exception e) {
            sb.append("\n⚠️ Learning pass failed (graph build unaffected):\n")
              .append("  - **Error**: ").append(e.getMessage()).append("\n");
            return "FAILED: " + e.getMessage();
        }
    }

    /** Renders the learned-layers section of the build result. */
    private static void appendLearningSummary(
            StringBuilder sb, CodeGraphLearningProvider.LearningSummary summary,
            CodeGraphReasoningConfig config) {
        sb.append("\nLearning (hybrid reasoner):\n");
        sb.append("  - **Status**: ").append(summary.status()).append("\n");
        if ("COMPLETED".equals(summary.status())) {
            sb.append("  - **KGE embeddings**: ").append(summary.kge() ? "trained" : "off").append("\n");
            sb.append("  - **PSL rules**: ").append(summary.pslRules()).append("\n");
            sb.append("  - **MEBN fragments**: ").append(summary.mebnFragments()).append("\n");
            sb.append("  - **PSL/MEBN**: trained\n");
        } else if ("SKIPPED_BELOW_MIN_GRAPH_SIZE".equals(summary.status())) {
            sb.append("  - **Reason**: graph below minGraphSize (")
              .append(config.getMinGraphSize()).append(")\n");
        } else if ("SKIPPED_UNCHANGED".equals(summary.status())) {
            sb.append("  - **Reason**: unchanged graph/config receipt\n");
        } else if ("SUPERSEDED".equals(summary.status())) {
            sb.append("  - **Reason**: graph changed while learning; no publication\n");
        }
    }

    /**
     * Explicit manual learning trigger via {@code code_graph action=learn}.
     * Respects {@code minGraphSize} but ignores the triggers list (manual
     * means now). Reports the same learned-layers section.
     */
    private ToolResult doLearnLocal(JsonNode params, String projectId, String cwd) {
        Optional<CodeGraphLearningProvider> provider = CodeGraphLearningProvider.load();
        if (provider.isEmpty()) {
            return ToolResult.error(
                    "Code graph learning is UNAVAILABLE in remote-only harness mode "
                            + "(local runtime not installed). Structural code_graph queries "
                            + "remain available; run `kompile install local-runtime` to enable "
                            + "local KGE/PSL/MEBN learning or pass `--url <server>` to use a "
                            + "remote Kompile server.");
        }
        Path indexDir = LocalCodeIndexer.getIndexDir(projectId);
        if (!Files.exists(indexDir.resolve("index.db"))) {
            return ToolResult.error("No index found for project '" + projectId +
                    "'. Run action='build' first.");
        }
        Path projectRoot = Path.of(cwd);
        Path graphPath = resolveGraphPath(projectRoot, projectId);
        if (graphPath == null) {
            return ToolResult.error("No projected KGraph found. Run action='build' first.");
        }
        try {
            CodeGraphReasoningConfig config = CodeGraphReasoningConfig.loadEffective(projectRoot);
            StringBuilder sb = new StringBuilder();
            CodeGraphLearningProvider.LearningSummary summary = provider.get().run(graphPath, config);
            appendLearningSummary(sb, summary, config);
            return ToolResult.success("learn: " + projectId, sb.toString());
        } catch (Exception e) {
            return ToolResult.error("Learning pass failed: " + e.getMessage());
        }
    }

    private ToolResult doLearningConfigGet(String cwd) {
        try {
            CodeGraphReasoningConfig config =
                    CodeGraphReasoningConfig.loadEffective(Path.of(cwd));
            String source = config.getLoadedFrom() == null
                    ? "built-in defaults" : config.getLoadedFrom().toString();
            return ToolResult.success("code graph learning config",
                    "Loaded from: " + source + "\n\n" + config.toJson(),
                    Map.of("source", source, "enabled", config.isEnabled(),
                            "kgeTraining", config.isKgeTraining()));
        } catch (Exception e) {
            return ToolResult.error("Could not read code graph learning config: " + e.getMessage());
        }
    }

    private ToolResult doLearningConfigUpdate(JsonNode params, String cwd) {
        String json = params.path("config_json").asText("");
        if (json.isBlank()) {
            return ToolResult.error("config_json is required for learning_config_update");
        }
        try {
            CodeGraphReasoningConfig config =
                    CodeGraphReasoningConfig.updateProject(Path.of(cwd), json);
            return ToolResult.success("code graph learning config updated",
                    "Saved to: " + config.getLoadedFrom() + "\n\n" + config.toJson(),
                    Map.of("source", config.getLoadedFrom().toString(),
                            "enabled", config.isEnabled(),
                            "kgeTraining", config.isKgeTraining()));
        } catch (Exception e) {
            return ToolResult.error("Could not update code graph learning config: " + e.getMessage());
        }
    }

    /** Locate the projected graph for this project from the coding-project metadata. */
    static Path resolveGraphPath(Path projectRoot, String projectId) {
        try {
            KompileProjectStore store = new KompileProjectStore();
            Path root = store.findProjectRoot(projectRoot).orElse(projectRoot);
            KompileProjectManifest manifest = store.load(root);
            if (manifest == null) {
                return null;
            }
            KompileCodingProject codingProject = manifest.getCodingProjects().stream()
                    .filter(cp -> projectId.equals(cp.getCodeProjectId()) || projectId.equals(cp.getId()))
                    .findFirst()
                    .orElse(null);
            if (codingProject == null) {
                return null;
            }
            String relative = codingProject.getMetadata().get("graphPath");
            if (relative == null || relative.isBlank()) {
                return null;
            }
            Path graphPath = root.resolve(relative).toAbsolutePath().normalize();
            Path realRoot = root.toRealPath();
            if (!Files.isRegularFile(graphPath) || !graphPath.toRealPath().startsWith(realRoot)) {
                return null;
            }
            return graphPath;
        } catch (Exception e) {
            return null;
        }
    }

    private ToolResult doRemoveDirectoryLocal(JsonNode params, String projectId) throws Exception {
        String dirPath = params.path("directory_path").asText("");
        if (dirPath.isBlank()) {
            return ToolResult.error("directory_path is required for remove_directory");
        }

        int graphs = ai.kompile.cli.main.codeindex.LocalCodeKGraphPublisher.remove(Path.of(dirPath), projectId);
        return ToolResult.success("remove_directory: " + dirPath,
                "Removed the local index and project-owned live graph projection from " + graphs + " graph(s). "
                        + "Source files, unrelated graph evidence and existing snapshots are preserved. "
                        + "A removal marker prevents background re-creation; use local_code_index action=index to restore.",
                Map.of("projectId", projectId, "updatedGraphs", graphs, "removed", true));
    }

    /**
     * BFS blast-radius analysis over the reverse dependency graph.
     */
    private ToolResult doImpactLocal(JsonNode params, String projectId, String cwd) {
        try {
            String filePaths = params.path("file_paths").asText("");
            if (filePaths.isEmpty()) filePaths = params.path("file_path").asText("");
            if (filePaths.isEmpty()) filePaths = params.path("query").asText("");
            if (filePaths.isEmpty()) {
                return ToolResult.error("'file_path' is required for impact analysis. " +
                        "Provide comma-separated relative paths of changed files.");
            }

            int maxDepth = params.path("max_depth").asInt(params.path("depth").asInt(0));
            Path indexDir = LocalCodeIndexer.getIndexDir(projectId);
            if (!Files.exists(indexDir.resolve("index.db"))) {
                return ToolResult.error("No index found for project '" + projectId +
                        "'. Run action='build' first.");
            }

            List<String> paths = Arrays.stream(filePaths.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();

            if (paths.size() == 1) {
                ImpactAnalyzer.FileImpact impact =
                        ImpactAnalyzer.analyzeFile(paths.get(0), indexDir, maxDepth);
                return ToolResult.success("impact: " + paths.get(0),
                        ImpactAnalyzer.formatFileImpact(impact),
                        Map.of("changedFile", impact.changedFile(),
                                "totalImpact", impact.totalImpact(),
                                "directDependents", impact.directDependents().size(),
                                "affectedTests", impact.affectedTests().size()));
            }

            ImpactAnalyzer.ImpactReport report =
                    ImpactAnalyzer.analyzeFiles(paths, indexDir, maxDepth);
            return ToolResult.success("impact: " + paths.size() + " files",
                    ImpactAnalyzer.formatReport(report),
                    Map.of("changedFiles", paths.size(),
                            "totalUniqueImpact", report.totalUniqueImpact()));
        } catch (Exception e) {
            return ToolResult.error("Impact analysis error: " + e.getMessage());
        }
    }

    /**
     * Multi-signal ranked search using the local index.
     */
    private ToolResult doRankedSearchLocal(JsonNode params, String projectId, String cwd) {
        try {
            String query = params.path("query").asText("");
            if (query.isEmpty()) return ToolResult.error("'query' is required for ranked_search");

            int topK = params.path("top_k").asInt(params.path("max_results").asInt(10));
            Path indexDir = LocalCodeIndexer.getIndexDir(projectId);

            if (!Files.exists(indexDir.resolve("index.db"))) {
                return ToolResult.error("No index found for project '" + projectId +
                        "'. Run action='build' first.");
            }

            CodeRelevanceRanker.RankedResults results =
                    CodeRelevanceRanker.rankedSearch(projectId, query, indexDir,
                            Path.of(cwd), topK);

            return ToolResult.success("ranked_search: " + query,
                    CodeRelevanceRanker.formatResults(results),
                    Map.of("query", query, "intent", results.intent().name(),
                            "resultCount", results.results().size()));
        } catch (Exception e) {
            return ToolResult.error("Ranked search error: " + e.getMessage());
        }
    }

    /**
     * Extract token-compressed signatures from indexed files.
     */
    private ToolResult doSignaturesLocal(JsonNode params, String projectId, String cwd) {
        try {
            Path indexDir = LocalCodeIndexer.getIndexDir(projectId);
            if (!Files.exists(indexDir.resolve("index.db"))) {
                return ToolResult.error("No index found for project '" + projectId +
                        "'. Run action='build' first.");
            }

            String filePaths = params.path("file_paths").asText(
                    params.path("file_path").asText(""));

            if (!filePaths.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (String fp : filePaths.split(",")) {
                    String relPath = fp.trim();
                    SignatureExtractor.FileSignatures fs =
                            SignatureExtractor.extractFile(projectId, relPath, indexDir, Path.of(cwd));
                    if (fs != null) {
                        sb.append(SignatureExtractor.formatFileContext(fs)).append("\n");
                    } else {
                        sb.append("No signatures found for: ").append(relPath).append("\n");
                    }
                }
                return ToolResult.success("signatures", sb.toString());
            }

            SignatureExtractor.ProjectSignatures project =
                    SignatureExtractor.extractProject(projectId, indexDir, Path.of(cwd));
            String formatted = SignatureExtractor.formatAsContext(project);

            return ToolResult.success("signatures: " + projectId, formatted,
                    Map.of("projectId", projectId,
                            "totalFiles", project.totalFiles(),
                            "totalSignatures", project.totalSignatures(),
                            "reductionPercent", String.format("%.1f", project.overallReductionPercent())));
        } catch (Exception e) {
            return ToolResult.error("Signature extraction error: " + e.getMessage());
        }
    }

    /**
     * Score index quality 0-100 with grade.
     */
    private ToolResult doHealthLocal(JsonNode params, String projectId, String cwd) {
        try {
            Path indexDir = LocalCodeIndexer.getIndexDir(projectId);
            if (!Files.isDirectory(indexDir)) {
                return ToolResult.error("No index found for project '" + projectId +
                        "'. Run action='build' first.");
            }

            IndexHealthScorer.HealthScore hs = IndexHealthScorer.score(projectId, indexDir);
            String formatted = IndexHealthScorer.formatHealth(hs);

            return ToolResult.success("health: " + projectId, formatted,
                    Map.of("score", hs.score(), "grade", hs.grade(),
                            "totalFiles", hs.totalFiles(),
                            "totalEntities", hs.totalEntities()));
        } catch (Exception e) {
            return ToolResult.error("Health scoring error: " + e.getMessage());
        }
    }

    /**
     * Classify files into fast/balanced/powerful complexity tiers.
     */
    private ToolResult doRoutingLocal(JsonNode params, String projectId, String cwd) {
        try {
            Path indexDir = LocalCodeIndexer.getIndexDir(projectId);
            if (!Files.exists(indexDir.resolve("index.db"))) {
                return ToolResult.error("No index found for project '" + projectId +
                        "'. Run action='build' first.");
            }

            ComplexityClassifier.ProjectClassification pc =
                    ComplexityClassifier.classifyProject(projectId, indexDir);
            String formatted = ComplexityClassifier.formatClassification(pc);

            return ToolResult.success("routing: " + projectId, formatted,
                    Map.of("projectId", projectId,
                            "fast", pc.fastCount(),
                            "balanced", pc.balancedCount(),
                            "powerful", pc.powerfulCount()));
        } catch (Exception e) {
            return ToolResult.error("Complexity routing error: " + e.getMessage());
        }
    }

    /**
     * Blended search: auto-detects query type and routes to optimal strategy combination.
     */
    private ToolResult doBlendedSearchLocal(JsonNode params, String projectId, String cwd) {
        try {
            String query = params.path("query").asText("");
            if (query.isEmpty()) return ToolResult.error("'query' is required for blended_search");

            int topK = params.path("top_k").asInt(params.path("max_results").asInt(10));
            Path indexDir = LocalCodeIndexer.getIndexDir(projectId);
            if (!Files.exists(indexDir.resolve("index.db"))) {
                return ToolResult.error("No index found for project '" + projectId +
                        "'. Run action='build' first.");
            }

            BlendedCodeSearch.BlendedResult results =
                    BlendedCodeSearch.search(projectId, query, indexDir, Path.of(cwd), topK);
            String formatted = BlendedCodeSearch.formatResults(results);

            return ToolResult.success("blended_search: " + query, formatted,
                    Map.of("query", query, "queryType", results.queryType().name(),
                            "intent", results.intent().name(),
                            "resultCount", results.results().size(),
                            "hasCompressedContext", results.compressedContext() != null));
        } catch (Exception e) {
            return ToolResult.error("Blended search error: " + e.getMessage());
        }
    }
}
