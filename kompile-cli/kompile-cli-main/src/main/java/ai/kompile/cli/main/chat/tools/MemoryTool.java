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
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.ReminderManager;
import ai.kompile.cli.main.sources.HarnessComponent;
import ai.kompile.cli.main.sources.HarnessSourceConfig;
import ai.kompile.cli.main.sources.HarnessSourceService;
import ai.kompile.cli.main.sync.PeerSearchClient;
import ai.kompile.cli.main.sync.SyncCatalog;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Persistent memory tool that provides three complementary layers of
 * cross-session memory for the kompile chat CLI:
 *
 * <ol>
 *   <li><b>Flat markdown files</b> — {@code read}/{@code write}/{@code append}/
 *       {@code list}/{@code search} raw markdown files in the memory directory
 *       (the original Claude-Code-style MEMORY.md + topic files).</li>
 *   <li><b>Typed memories</b> — {@code save}/{@code forget}/{@code recall}/
 *       {@code types} store individual memory files with YAML frontmatter
 *       ({@code name}, {@code description}, {@code type}) and automatically
 *       maintain a {@code MEMORY.md} index. Types follow the Claude-Code
 *       auto-memory taxonomy: {@code user}, {@code feedback}, {@code project},
 *       {@code reference}.</li>
 *   <li><b>Knowledge graph</b> — {@code create_entity}, {@code create_relation},
 *       {@code add_observation}, {@code delete_entity}, {@code delete_relation},
 *       {@code delete_observation}, {@code read_graph}, {@code search_nodes},
 *       and {@code open_nodes} implement the official MCP memory server API
 *       against a JSONL-backed graph ({@code graph.jsonl}).</li>
 * </ol>
 *
 * <p>Memory is stored at two scopes:
 * <ul>
 *   <li><b>Global</b>: {@code ~/.kompile/memory/} - user-wide preferences and
 *       cross-project knowledge</li>
 *   <li><b>Project</b>: {@code .kompile/memory/} - project-specific
 *       architecture decisions, conventions, debugging notes</li>
 * </ul>
 */
public class MemoryTool implements CliTool {

    private static final String MEMORY_DIR = "memory";
    private static final String DEFAULT_FILE = "MEMORY.md";
    private static final String INDEX_FILE = "MEMORY.md";
    private static final String GRAPH_FILE = "graph.jsonl";

    private static final String MISSING_FLAT_FILE_ERROR =
            "'file' is required for write/append (e.g. file=\"notes.md\"); for a new memory use "
                    + "action='save' instead, which creates a typed memory file and updates the "
                    + "MEMORY.md index for you, or pass file=\"MEMORY.md\" to edit the index on purpose.";

    static final int MAX_MEMORY_FILE_SIZE = 50_000; // ~50KB
    private static final int MAX_MAIN_MEMORY_LINES = 200;
    private static final int DEFAULT_SEARCH_RESULTS = 20;
    private static final int DEFAULT_RECALL_RESULTS = 5;
    private static final int MAX_RECALL_RESULTS = 100;
    private static final int MAX_RECALL_BODY_CHARS = 1_800;
    private static final int FULL_RECALL_BODY_CHARS = 8_000;
    private static final int DEFAULT_STALE_PRUNE_DAYS = 60;
    public static final String TASK_MEMORY_HEADER = "[Task-relevant memories]\n";
    public static final int TASK_MEMORY_CONTEXT_CHARS = 2_400;
    private static final int TASK_MEMORY_BODY_CHARS = 900;
    private static final int TASK_MEMORY_MAX_RESULTS = 3;
    private static final double RECENCY_HALF_LIFE_DAYS = 60.0;
    private static final Pattern EPHEMERAL_FEEDBACK_NAME = Pattern.compile(
            "(?i)(^|[_-])(test_20[0-9]{2}|diagnosis_20[0-9]{2}|attempt[_-]?[0-9]+|20[0-9]{2}_[0-9]{2}_[0-9]{2}_)");
    private static final Set<String> TASK_QUERY_STOP_WORDS = Set.of(
            "the", "and", "for", "are", "but", "not", "you", "all", "can", "had", "her", "was", "one",
            "our", "out", "has", "what", "when", "how", "who", "which", "where", "why", "this", "that",
            "with", "from", "they", "been", "have", "will", "would", "could", "should", "does", "did",
            "about", "into", "than", "then", "them", "these", "those", "some", "just", "also", "more",
            "other", "very", "much", "such", "there", "their", "here", "make", "like", "look", "need",
            "want", "please", "currently", "biggest", "loading", "through", "before", "after", "better",
            "never", "always", "right", "many", "able", "each", "every", "same", "only", "still", "over",
            "doing", "done", "going", "trying", "using", "used", "being", "really", "actually", "proceed",
            "something", "anything", "everything", "nothing", "think", "seem", "because", "while", "again",
            "write", "read", "turn", "turns", "kompile");
    /**
     * Budget for the MEMORY.md indexes every turn carries; an index past it is selected,
     * not cut. Sized to sit beside the incident section inside the chat's 6000-char
     * memory envelope, so the envelope's own cut never reaches it.
     */
    public static final int MAX_CONTEXT_INDEX_CHARS = 4_000;
    /** The global index's share when a project index exists too; what it leaves goes to the project. */
    private static final int GLOBAL_INDEX_SHARE = 1_500;
    private static final int MAX_CONTEXT_ENTRY_CHARS = 240;
    private static final Pattern STANDING_HEADING =
            Pattern.compile("(?i)\\b(standing|mandates?|guidance)\\b");

    static final Set<String> MEMORY_TYPES =
            Set.of("user", "feedback", "project", "reference");

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private static final DateTimeFormatter TIMESTAMP_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                    .withZone(ZoneId.systemDefault());

    private final Path claudeHome;
    private final ExternalHarnessMemoryDiscovery harnessDiscovery;
    private volatile MemoryObserverService.LlmCompleter observerCompleter;

    public void setObserverCompleter(MemoryObserverService.LlmCompleter completer) {
        this.observerCompleter = completer;
    }

    public MemoryTool() {
        this(Paths.get(System.getProperty("user.home"), ".claude"),
                new ExternalHarnessMemoryDiscovery());
    }

    MemoryTool(Path claudeHome) {
        this(claudeHome, new ExternalHarnessMemoryDiscovery(
                claudeHome.toAbsolutePath().normalize().getParent(), claudeHome, Map.of()));
    }

    MemoryTool(ExternalHarnessMemoryDiscovery harnessDiscovery) {
        this(harnessDiscovery.resolveClaudeHome(), harnessDiscovery);
    }

    private MemoryTool(Path claudeHome, ExternalHarnessMemoryDiscovery harnessDiscovery) {
        this.claudeHome = claudeHome.toAbsolutePath().normalize();
        this.harnessDiscovery = harnessDiscovery;
    }

    @Override
    public String id() { return "memory"; }

    @Override
    public String description() {
        return "Persistent memory across sessions. Start with typed memory: "
                + "'recall' (query=<topic>) to retrieve relevant memories and 'save' "
                + "(memoryType=user|feedback|project|reference, name, description, content) to store "
                + "durable facts, preferences, or corrections (merges near-duplicates and auto-indexes MEMORY.md); "
                + "'forget' by name, 'types', 'compact' (dry-run unless apply=true), 'merge' (names[]), "
                + "'stats', 'prune', 'sync_index', 'changelog', 'timeline', 'observe'. "
                + "Flat & unified search: 'search' (query=<topic>) runs ranked retrieval across project/global "
                + "Kompile memory and third-party harness memory (Hermes, Claude Code, Codex, Antigravity/agy, "
                + "Gemini, Qwen, OpenCode); 'read', 'write', 'append', 'list' manage markdown files in "
                + ".kompile/memory/ (project) or ~/.kompile/memory/ (global). "
                + "Third-party harnesses: 'discover_harnesses', 'read_harness', 'import_harness', "
                + "'scan_providers', 'read_claude'. "
                + "Knowledge graph (graph.jsonl): 'create_entity', 'create_relation', 'add_observation', "
                + "'delete_entity', 'delete_relation', 'delete_observation', 'read_graph', 'search_nodes', 'open_nodes'. "
                + "Default scope is 'project'; pass scope='global' for cross-project memory.";
    }

    @Override
    public String compactHint() {
        return "Persistent memory. Core actions: recall(query), save(memoryType=user|feedback|project|reference, "
                + "name, description, content), search(query), read(file), list, forget(name). Default scope='project'.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectMapper om = JsonUtils.standardMapper();
        ObjectNode schema = om.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");

        ObjectNode actionProp = props.putObject("action");
        actionProp.put("type", "string");
        ArrayNode actionEnum = actionProp.putArray("enum");
        for (String a : List.of(
                "recall", "save", "search", "read", "write", "append", "list", "forget",
                "types", "compact", "merge", "stats", "prune", "sync_index", "changelog", "timeline", "observe",
                "discover_harnesses", "read_harness", "import_harness", "scan_providers", "read_claude",
                "create_entity", "create_relation", "add_observation",
                "delete_entity", "delete_relation", "delete_observation",
                "read_graph", "search_nodes", "open_nodes")) {
            actionEnum.add(a);
        }
        actionProp.put("description",
                "Core: recall|save|search|read|write|append|list|forget. "
                        + "Also: maintenance, harnesses (read_claude, discover_harnesses), or graph ops.");
        addStringProp(props, "scope", "'project' (default) or 'global'");
        addStringProp(props, "file", "Topic file for flat/harness ops (default MEMORY.md for read)");
        addStringProp(props, "content", "Body text for save/write/append/merge");
        addStringProp(props, "query", "Search query (recall, search across all provider memory, search_nodes)");
        addStringProp(props, "harness", "Third-party harness filter (claude, codex, agy, gemini, qwen, opencode, hermes)");
        ObjectNode includeHarnesses = props.putObject("include_harnesses");
        includeHarnesses.put("type", "boolean");
        includeHarnesses.put("description", "For recall: include third-party harness memories");
        addStringProp(props, "memoryType", "user|feedback|project|reference");
        addStringProp(props, "name", "Memory name (save/forget) or entity name");
        addStringProp(props, "description", "One-line MEMORY.md index summary (save)");
        addStringProp(props, "supersedes", "Older memory file/name replaced by this save");
        ObjectNode multiplicityProp = props.putObject("multiplicity");
        multiplicityProp.put("type", "string");
        ArrayNode multEnum = multiplicityProp.putArray("enum");
        multEnum.add("single").add("list");
        multiplicityProp.put("description",
                "Optional write-time reconciliation multiplicity (arXiv:2612.46553): 'single' replaces the prior value "
                        + "on the same slot/alias; 'list' preserves existing items and merges new non-duplicate entries.");
        addStringArrayProp(props, "aliases",
                "Optional slot aliases so updates under alternate names reconcile to this canonical memory instead of drifting");
        addStringArrayProp(props, "paths", "Path globs that auto-surface this memory on read/edit");
        addStringArrayProp(props, "commands", "Command patterns that auto-surface this memory");
        addStringArrayProp(props, "tags", "Topical tags");
        addIntegerProp(props, "top_k", "Max matches (default 5 recall, 20 search, max 100)");
        ObjectNode full = props.putObject("full");
        full.put("type", "boolean");
        full.put("description", "For recall: return full bodies (default false)");
        ObjectNode associativeExpand = props.putObject("associative_expand");
        associativeExpand.put("type", "boolean");
        associativeExpand.put("description",
                "For recall: enable SparseMem-style LLM-free associative + MemoryChangeLog temporal-neighbor expansion "
                        + "to recover indirect evidence linked to top hits (default false, arXiv:2612.47959)");
        ObjectNode includePeers = props.putObject("include_peers");
        includePeers.put("type", "boolean");
        includePeers.put("description", "Also search paired TLS peers (default false)");
        addStringProp(props, "peer", "Paired TLS peer name (or 'all')");
        ObjectNode includeSources = props.putObject("include_sources");
        includeSources.put("type", "boolean");
        includeSources.put("description", "Query enabled harness sources (false to opt out)");
        addStringProp(props, "source", "Remote harness source or third-party harness name");
        ObjectNode staleDays = props.putObject("stale_days");
        staleDays.put("type", "integer");
        staleDays.put("minimum", 1);
        staleDays.put("description", "Age in days before unused memory is stale (default 60)");
        ObjectNode apply = props.putObject("apply");
        apply.put("type", "boolean");
        apply.put("description", "For compact/prune: true applies changes; default dry-run");

        // Array params for batch ops (graph + bulk typed operations)
        addArrayProp(props, "entities", "create_entity: [{name, entityType, observations[]}]");
        addArrayProp(props, "relations", "create_relation/delete_relation: [{from, to, relationType}]");
        addArrayProp(props, "observations", "add_observation: [{entityName, contents[]}]");
        addArrayProp(props, "deletions", "delete_observation: [{entityName, observations[]}]");
        addArrayProp(props, "names", "Names for merge, delete_entity, or open_nodes");

        schema.putArray("required").add("action");
        return schema;
    }

    private static void addStringProp(ObjectNode props, String name, String desc) {
        ObjectNode p = props.putObject(name);
        p.put("type", "string");
        p.put("description", desc);
    }

    private static void addIntegerProp(ObjectNode props, String name, String desc) {
        ObjectNode p = props.putObject(name);
        p.put("type", "integer");
        p.put("minimum", 1);
        p.put("maximum", MAX_RECALL_RESULTS);
        p.put("description", desc);
    }

    private static void addArrayProp(ObjectNode props, String name, String desc) {
        ObjectNode p = props.putObject(name);
        p.put("type", "array");
        p.put("description", desc);
        p.putObject("items").put("type", "object");
    }

    private static void addStringArrayProp(ObjectNode props, String name, String desc) {
        ObjectNode p = props.putObject(name);
        p.put("type", "array");
        p.put("description", desc);
        p.putObject("items").put("type", "string");
    }

    @Override
    public String permissionKey() { return "memory"; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        context.checkPermission(permissionKey(), "Access persistent memory");

        String action = params.path("action").asText("");
        String scope = params.path("scope").asText("project");
        Path memDir = resolveMemoryDir(scope, context.getWorkingDirectory());

        try {
            switch (action) {
                // Flat markdown file operations
                case "read": {
                    String explicitSource = params.path("source").asText("").trim();
                    if (!explicitSource.isEmpty() && !"all".equalsIgnoreCase(explicitSource)) {
                        return readSourceMemory(params, context.getWorkingDirectory());
                    }
                    String explicitPeer = params.path("peer").asText("").trim();
                    if (!explicitPeer.isEmpty() && !"all".equalsIgnoreCase(explicitPeer)) {
                        return readPeerMemory(params, scope);
                    }
                    String sanitized = sanitizeFileName(params.path("file").asText(DEFAULT_FILE));
                    if (!Files.exists(memDir.resolve(sanitized))) {
                        if (shouldQuerySources(params)) {
                            ToolResult remote = readFromAnySourceMemory(sanitized, context.getWorkingDirectory());
                            if (remote != null) return remote;
                        }
                        if (shouldQueryPeers(params)) {
                            ToolResult remote = readFromAnyPeerMemory(sanitized, scope);
                            if (remote != null) return remote;
                        }
                    }
                    return readMemory(memDir, sanitized, scope);
                }
                case "write": {
                    String file = params.path("file").asText("").trim();
                    if (file.isEmpty()) return ToolResult.error(MISSING_FLAT_FILE_ERROR);
                    String explicitSource = params.path("source").asText("").trim();
                    String explicitPeer = params.path("peer").asText("").trim();
                    String targetSource = resolveWriteSource(explicitSource, explicitPeer);
                    if (targetSource != null) {
                        if (context.isSupervisedChild()) {
                            return ToolResult.error("Delegated children cannot write directly to remote harness sources.");
                        }
                        return writeSourceMemory(targetSource, sanitizeFileName(file),
                                params.path("content").asText(""), context.getWorkingDirectory());
                    }
                    if (!explicitPeer.isEmpty() && !"all".equalsIgnoreCase(explicitPeer) && !"local".equalsIgnoreCase(explicitSource)) {
                        if (context.isSupervisedChild()) {
                            return ToolResult.error("Delegated children cannot write directly to remote peers.");
                        }
                        return writePeerMemory(explicitPeer, sanitizeFileName(file),
                                params.path("content").asText(""));
                    }
                    return writeMemory(memDir, sanitizeFileName(file),
                            params.path("content").asText(""), scope);
                }
                case "append": {
                    String file = params.path("file").asText("").trim();
                    if (file.isEmpty()) return ToolResult.error(MISSING_FLAT_FILE_ERROR);
                    String explicitSource = params.path("source").asText("").trim();
                    String explicitPeer = params.path("peer").asText("").trim();
                    String targetSource = resolveWriteSource(explicitSource, explicitPeer);
                    if (targetSource != null) {
                        if (context.isSupervisedChild()) {
                            return ToolResult.error("Delegated children cannot append directly to remote harness sources.");
                        }
                        return appendSourceMemory(targetSource, sanitizeFileName(file),
                                params.path("content").asText(""), context.getWorkingDirectory());
                    }
                    return appendMemory(memDir, sanitizeFileName(file),
                            params.path("content").asText(""), scope);
                }
                case "list": {
                    String explicitSource = params.path("source").asText("").trim();
                    if (!explicitSource.isEmpty() && !"all".equalsIgnoreCase(explicitSource)) {
                        return listSourceMemories(explicitSource, context.getWorkingDirectory());
                    }
                    String explicitPeer = params.path("peer").asText("").trim();
                    if (!explicitPeer.isEmpty() && !"all".equalsIgnoreCase(explicitPeer)) {
                        return listPeerMemories(explicitPeer);
                    }
                    return listMemoryFiles(context.getWorkingDirectory(), params);
                }
                case "search": {
                    int topK = boundedTopK(params.path("top_k").asInt(DEFAULT_SEARCH_RESULTS),
                            DEFAULT_SEARCH_RESULTS);
                    String query = params.path("query").asText("");
                    ToolResult localResult = searchMemory(query, context.getWorkingDirectory(), topK);
                    if (!localResult.isError()) {
                        if (shouldQueryPeers(params)) {
                            localResult = appendPeerMemoryResults(localResult, query, "", topK, params, context.getWorkingDirectory());
                        }
                        if (shouldQuerySources(params)) {
                            localResult = appendSourceMemoryResults(localResult, query, topK, params, context.getWorkingDirectory());
                        }
                    }
                    return localResult;
                }

                // Typed memory operations
                case "save": {
                    String explicitSource = params.path("source").asText("").trim();
                    String explicitPeer = params.path("peer").asText("").trim();
                    String targetSource = resolveWriteSource(explicitSource, explicitPeer);
                    if (targetSource != null) {
                        if (context.isSupervisedChild()) {
                            return ToolResult.error("Delegated children cannot save directly to remote harness sources.");
                        }
                        return saveRemoteTypedMemory(targetSource, null, params, context.getWorkingDirectory());
                    }
                    if (!explicitPeer.isEmpty() && !"all".equalsIgnoreCase(explicitPeer) && !"local".equalsIgnoreCase(explicitSource)) {
                        if (context.isSupervisedChild()) {
                            return ToolResult.error("Delegated children cannot save directly to remote peers.");
                        }
                        return saveRemoteTypedMemory(null, explicitPeer, params, context.getWorkingDirectory());
                    }
                    return saveTypedMemory(memDir, params, scope, context.getSessionId());
                }
                case "forget": {
                    String explicitSource = params.path("source").asText("").trim();
                    String explicitPeer = params.path("peer").asText("").trim();
                    String targetSource = resolveWriteSource(explicitSource, explicitPeer);
                    if (targetSource != null) {
                        if (context.isSupervisedChild()) {
                            return ToolResult.error("Delegated children cannot delete memories from remote harness sources.");
                        }
                        return forgetRemoteMemory(targetSource, null, params, context.getWorkingDirectory());
                    }
                    if (!explicitPeer.isEmpty() && !"all".equalsIgnoreCase(explicitPeer) && !"local".equalsIgnoreCase(explicitSource)) {
                        if (context.isSupervisedChild()) {
                            return ToolResult.error("Delegated children cannot delete memories from remote peers.");
                        }
                        return forgetRemoteMemory(null, explicitPeer, params, context.getWorkingDirectory());
                    }
                    return forgetTypedMemory(memDir, params, scope, context.getSessionId());
                }
                case "recall": {
                    ToolResult localResult = recallTypedMemory(memDir, params, scope, context.getWorkingDirectory());
                    if (!localResult.isError()) {
                        int topK = boundedTopK(params.path("top_k").asInt(DEFAULT_RECALL_RESULTS),
                                DEFAULT_RECALL_RESULTS);
                        String q = params.path("query").asText("").trim();
                        if (shouldQueryHarnesses(params)) {
                            localResult = appendHarnessMemoryResults(localResult, q, topK, params, context.getWorkingDirectory());
                        }
                        if (shouldQueryPeers(params)) {
                            localResult = appendPeerMemoryResults(localResult, q,
                                    params.path("memoryType").asText("").trim().toLowerCase(Locale.ROOT),
                                    topK, params, context.getWorkingDirectory());
                        }
                        if (shouldQuerySources(params)) {
                            localResult = appendSourceMemoryResults(localResult, q, topK, params, context.getWorkingDirectory());
                        }
                    }
                    return localResult;
                }
                case "types":
                    return listByType(memDir, params, scope);
                case "compact":
                    return compactMemory(memDir, params.path("apply").asBoolean(false), scope, context.getSessionId());
                case "merge":
                    return mergeMemories(memDir, params, scope, context.getSessionId());
                case "stats":
                    return statsMemory(memDir, scope, params.path("stale_days").asInt(DEFAULT_STALE_PRUNE_DAYS));
                case "prune":
                    return pruneMemory(memDir, scope,
                            params.path("stale_days").asInt(DEFAULT_STALE_PRUNE_DAYS),
                            params.path("apply").asBoolean(false), context.getSessionId());
                case "sync_index":
                    return syncIndexMemory(memDir, scope, context.getSessionId());
                case "changelog":
                    return changelogMemory(memDir, scope, params);
                case "timeline":
                    return timelineMemory(memDir, scope, params, context.getSessionId());
                case "observe":
                    return observeMemory(memDir, scope, params);

                // Third-party harness memory discovery (Hermes, Claude, Codex, Antigravity/agy, Gemini, Qwen, OpenCode)
                case "discover_harnesses":
                case "list_harnesses":
                case "harnesses":
                    return discoverHarnessMemories(params, context.getWorkingDirectory());
                case "read_harness":
                case "read_provider":
                case "read_external":
                    return readHarnessMemory(params, context.getWorkingDirectory());
                case "import_harness":
                case "import_provider":
                    return importHarnessMemory(memDir, params, scope, context.getWorkingDirectory(), context.getSessionId());
                case "scan_providers":
                case "scan_provider":
                    return scanProviderMemories(params, context.getWorkingDirectory());
                case "read_claude":
                case "read_claude_memory":
                    return readClaudeMemory(params, context.getWorkingDirectory());

                // Knowledge graph operations (MCP memory server API)
                case "create_entity":
                case "create_entities":
                    return createEntities(memDir, params, scope);
                case "create_relation":
                case "create_relations":
                    return createRelations(memDir, params, scope);
                case "add_observation":
                case "add_observations":
                    return addObservations(memDir, params, scope);
                case "delete_entity":
                case "delete_entities":
                    return deleteEntities(memDir, params, scope);
                case "delete_relation":
                case "delete_relations":
                    return deleteRelations(memDir, params, scope);
                case "delete_observation":
                case "delete_observations":
                    return deleteObservations(memDir, params, scope);
                case "read_graph":
                    return readGraph(memDir, scope);
                case "search_nodes":
                    return searchNodes(memDir, params.path("query").asText(""), scope);
                case "open_nodes":
                    return openNodes(memDir, params, scope);

                default:
                    return ToolResult.error("Unknown action: '" + action + "'. Flat: "
                            + "read|write|append|list|search. Typed: save|forget|recall|types|compact|merge|stats|prune|sync_index|changelog. "
                            + "Graph: create_entity|create_relation|add_observation|"
                            + "delete_entity|delete_relation|delete_observation|"
                            + "read_graph|search_nodes|open_nodes.");
            }
        } catch (IOException e) {
            return ToolResult.error("I/O error: " + e.getMessage());
        }
    }

    // ========================================================================
    // Flat markdown file operations (original MemoryTool behavior)
    // ========================================================================

    private ToolResult readMemory(Path memDir, String fileName, String scope) {
        Path file = memDir.resolve(fileName);
        if (!Files.exists(file)) {
            return ToolResult.success("No " + scope + " memory file found at: " + file
                    + "\nUse action='write' to create one.");
        }

        try {
            String content = Files.readString(file, StandardCharsets.UTF_8);
            if (!fileName.equals(DEFAULT_FILE)) {
                recordUsageBestEffort(memDir, List.of(fileName), false);
            }
            if (fileName.equals(DEFAULT_FILE)) {
                String[] lines = content.split("\n");
                if (lines.length > MAX_MAIN_MEMORY_LINES) {
                    return ToolResult.success("memory: " + scope + "/" + fileName, content,
                            Map.of("scope", scope, "file", fileName,
                                    "lines", lines.length,
                                    "warning", "MEMORY.md exceeds " + MAX_MAIN_MEMORY_LINES
                                            + " lines. Consider moving details to topic files."));
                }
            }
            return ToolResult.success("memory: " + scope + "/" + fileName, content,
                    Map.of("scope", scope, "file", fileName));
        } catch (IOException e) {
            return ToolResult.error("Error reading memory file: " + e.getMessage());
        }
    }

    private ToolResult writeMemory(Path memDir, String fileName, String content, String scope) {
        if (content.isEmpty()) {
            return ToolResult.error("content is required for 'write' action");
        }

        if (content.length() > MAX_MEMORY_FILE_SIZE) {
            return ToolResult.error("Content too large (" + content.length()
                    + " chars). Maximum is " + MAX_MEMORY_FILE_SIZE
                    + ". Break into topic files.");
        }

        Path file = memDir.resolve(fileName);
        try {
            Files.createDirectories(memDir);
            writeAtomically(file, content);
            int lines = content.split("\n").length;
            new MemoryChangeLog(memDir).record("write", scope, fileName,
                    "Wrote " + fileName + " (" + lines + " lines)", lines, 0, null, null);

            String warning = null;
            if (fileName.equals(DEFAULT_FILE) && lines > MAX_MAIN_MEMORY_LINES) {
                warning = "MEMORY.md has " + lines + " lines (recommended max: "
                        + MAX_MAIN_MEMORY_LINES + "). Consider moving details to topic files.";
            }

            Map<String, Object> meta = warning != null
                    ? Map.of("scope", scope, "file", fileName, "lines", lines, "warning", warning)
                    : Map.of("scope", scope, "file", fileName, "lines", lines);

            return ToolResult.success("memory: wrote " + scope + "/" + fileName
                    + " (" + lines + " lines)", "Saved to " + file, meta);
        } catch (IOException e) {
            return ToolResult.error("Error writing memory file: " + e.getMessage());
        }
    }

    private ToolResult appendMemory(Path memDir, String fileName, String content, String scope) {
        if (content.isEmpty()) {
            return ToolResult.error("content is required for 'append' action");
        }

        Path file = memDir.resolve(fileName);
        try {
            Files.createDirectories(memDir);

            String existing = "";
            if (Files.exists(file)) {
                existing = Files.readString(file, StandardCharsets.UTF_8);
            }

            String timestamped = "\n\n## " + TIMESTAMP_FMT.format(Instant.now()) + "\n" + content;
            String newContent = existing + timestamped;

            if (newContent.length() > MAX_MEMORY_FILE_SIZE) {
                return ToolResult.error("Append would exceed maximum file size ("
                        + MAX_MEMORY_FILE_SIZE
                        + " chars). Use 'write' to replace or create a topic file.");
            }

            writeAtomically(file, newContent);
            int lines = newContent.split("\n").length;
            new MemoryChangeLog(memDir).record("append", scope, fileName,
                    "Appended to " + fileName, content.split("\n").length, 0, null, null);

            return ToolResult.success("memory: appended to " + scope + "/" + fileName
                            + " (" + lines + " lines)",
                    "Appended to " + file,
                    Map.of("scope", scope, "file", fileName, "lines", lines));
        } catch (IOException e) {
            return ToolResult.error("Error appending to memory file: " + e.getMessage());
        }
    }

    private ToolResult listMemoryFiles(Path workDir) {
        return listMemoryFiles(workDir, MAPPER.createObjectNode().put("include_sources", false));
    }

    private ToolResult listMemoryFiles(Path workDir, JsonNode params) {
        StringBuilder sb = new StringBuilder();

        Path projectDir = workDir.resolve(".kompile").resolve(MEMORY_DIR);
        sb.append("Project memory (").append(projectDir).append("):\n");
        listDir(projectDir, sb);

        Path globalDir = KompileHome.homeDirectory().toPath().resolve(MEMORY_DIR);
        sb.append("\nGlobal memory (").append(globalDir).append("):\n");
        listDir(globalDir, sb);

        Map<String, Object> meta = new LinkedHashMap<>();
        if (shouldQueryPeers(params)) {
            appendPeerMemoryList(sb, meta);
        }
        if (shouldQuerySources(params)) {
            appendSourceMemoryList(sb, workDir, meta);
        }

        return ToolResult.success("memory: list", sb.toString(), meta);
    }

    private void listDir(Path dir, StringBuilder sb) {
        if (!Files.exists(dir)) {
            sb.append("  (empty - no memory files yet)\n");
            return;
        }

        try (var files = Files.list(dir)) {
            var list = files.filter(p -> !Files.isDirectory(p))
                    .filter(p -> !p.getFileName().toString().startsWith(".memory-index.db"))
                    .filter(p -> !p.getFileName().toString().endsWith(".tmp"))
                    .sorted()
                    .toList();

            if (list.isEmpty()) {
                sb.append("  (empty)\n");
                return;
            }

            for (Path f : list) {
                try {
                    long size = Files.size(f);
                    String[] lines = Files.readString(f, StandardCharsets.UTF_8).split("\n");
                    sb.append(String.format("  %-30s %5d lines  %6d bytes%n",
                            f.getFileName(), lines.length, size));
                } catch (IOException e) {
                    sb.append("  ").append(f.getFileName()).append(" (unreadable)\n");
                }
            }
        } catch (IOException e) {
            sb.append("  (error listing: ").append(e.getMessage()).append(")\n");
        }
    }

    ToolResult searchMemory(String query, Path workDir) {
        return searchMemory(query, workDir, DEFAULT_SEARCH_RESULTS);
    }

    /**
     * Flat search across project memory, global memory and provider memory files.
     *
     * <p>All sources are ranked together and cut to {@code top_k} once: previously each scope
     * was handed the whole budget and provider files were appended unranked, so the same
     * memory could be listed several times and {@code top_k} was not honoured. A file name
     * present in more than one scope is reported once (project wins). Index hits come first
     * by relevance, then everything newest first.</p>
     */
    ToolResult searchMemory(String query, Path workDir, int maxResults) {
        query = query == null ? "" : query.trim();
        if (query.isEmpty()) {
            return ToolResult.error("query is required for 'search' action");
        }

        String queryLower = query.toLowerCase();
        Map<String, SearchHit> hits = new LinkedHashMap<>();

        Path projectDir = workDir.resolve(".kompile").resolve(MEMORY_DIR);
        for (SearchHit hit : indexedSearch(projectDir, "project", query)) {
            hits.putIfAbsent(hit.file, hit);
        }

        Path globalDir = KompileHome.homeDirectory().toPath().resolve(MEMORY_DIR);
        for (SearchHit hit : indexedSearch(globalDir, "global", query)) {
            hits.putIfAbsent(hit.file, hit);
        }

        for (ExternalHarnessMemoryDiscovery.HarnessSummary summary : harnessDiscovery.discoverAll(workDir, "")) {
            for (ExternalHarnessMemoryDiscovery.DiscoveredFile df : summary.files()) {
                SearchHit hit = searchFile(df.absolutePath(), queryLower, summary.harness());
                if (hit != null) {
                    String dedupKey = summary.harness() + ":" + df.displayPath();
                    hits.putIfAbsent(dedupKey, hit);
                }
            }
        }

        if (hits.isEmpty()) {
            return ToolResult.success("No memory matches for: " + query);
        }

        List<SearchHit> ranked = new ArrayList<>(hits.values());
        ranked.sort(Comparator.comparingInt((SearchHit h) -> h.score).reversed()
                .thenComparing(h -> -h.lastModified)
                .thenComparing(h -> h.file));
        if (ranked.size() > maxResults) {
            ranked = new ArrayList<>(ranked.subList(0, maxResults));
        }

        StringBuilder sb = new StringBuilder();
        int matchCount = 0;
        for (SearchHit hit : ranked) {
            matchCount += hit.lines;
            sb.append("\n").append(hit.source).append("/").append(hit.file).append(":\n");
            sb.append(hit.snippet);
        }

        return ToolResult.success("memory: search '" + query + "'", sb.toString(),
                Map.of("query", query, "matchCount", matchCount, "top_k", maxResults,
                        "results", ranked.size()));
    }

    private static boolean shouldQueryPeers(JsonNode params) {
        return params.path("include_peers").asBoolean(false)
                || !params.path("peer").asText("").trim().isEmpty();
    }

    private static boolean shouldQueryHarnesses(JsonNode params) {
        if (params.path("include_harnesses").asBoolean(false)) {
            return true;
        }
        String harness = params.path("harness").asText("").trim();
        if (!harness.isEmpty()) {
            return true;
        }
        String source = params.path("source").asText("").trim();
        return !source.isEmpty() && ExternalHarnessMemoryDiscovery.isKnownHarness(source);
    }

    private static boolean shouldQuerySources(JsonNode params) {
        String source = params.path("source").asText("").trim();
        if (!source.isEmpty()) {
            if (ExternalHarnessMemoryDiscovery.isKnownHarness(source)
                    && !isConfiguredRemoteSource(source)) {
                return false;
            }
            return true;
        }
        if (params.has("include_sources")) {
            return params.path("include_sources").asBoolean(false);
        }
        if (shouldQueryPeers(params)) {
            return false;
        }
        return hasAutoMemorySources();
    }

    private static boolean isConfiguredRemoteSource(String name) {
        try {
            Path home = KompileHome.homeDirectory().toPath();
            if (!Files.isRegularFile(HarnessSourceConfig.configFile(home))) {
                return false;
            }
            HarnessSourceConfig cfg = HarnessSourceConfig.load(home);
            return cfg.sources.containsKey(name);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean hasAutoMemorySources() {
        try {
            Path home = KompileHome.homeDirectory().toPath();
            if (!Files.isRegularFile(HarnessSourceConfig.configFile(home))) {
                return false;
            }
            HarnessSourceConfig cfg = HarnessSourceConfig.load(home);
            for (HarnessSourceConfig.SourceEntry se : cfg.sources.values()) {
                if (se != null && se.enabled && se.autoIncludeInSearch && se.allowsRead()
                        && se.componentSet().contains(HarnessComponent.MEMORIES)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
            // Fall back to local-only when config cannot be read.
        }
        return false;
    }

    private ToolResult readFromAnySourceMemory(String file, Path workDir) {
        try {
            Path home = KompileHome.homeDirectory().toPath();
            if (!Files.isRegularFile(HarnessSourceConfig.configFile(home))) {
                return null;
            }
            HarnessSourceConfig cfg = HarnessSourceConfig.load(home);
            HarnessSourceService svc = new HarnessSourceService(home, workDir);
            for (Map.Entry<String, HarnessSourceConfig.SourceEntry> e : cfg.sources.entrySet()) {
                HarnessSourceConfig.SourceEntry se = e.getValue();
                if (se == null || !se.enabled || !se.allowsRead()
                        || !se.componentSet().contains(HarnessComponent.MEMORIES)) {
                    continue;
                }
                try {
                    ObjectNode resp = svc.read(e.getKey(), HarnessComponent.MEMORIES, file, 1, 2000);
                    Map<String, Object> meta = new LinkedHashMap<>();
                    meta.put("source", e.getKey());
                    meta.put("sourceType", resp.path("sourceType").asText(""));
                    meta.put("file", file);
                    meta.put("totalLines", resp.path("totalLines").asInt());
                    meta.put("truncated", resp.path("truncated").asBoolean(false));
                    return ToolResult.success("memory [source:" + e.getKey() + "]: " + file,
                            resp.path("content").asText(""), meta);
                } catch (Exception ignored) {
                    // Try next configured source.
                }
            }
        } catch (Exception ignored) {
            // Fall back to local not-found response.
        }
        return null;
    }

    private ToolResult readFromAnyPeerMemory(String file, String scope) {
        try {
            Path home = KompileHome.homeDirectory().toPath();
            for (String peerName : PeerSearchClient.listTlsPeers(home)) {
                try {
                    ObjectNode resp = PeerSearchClient.readFromPeer(
                            home, peerName, SyncCatalog.MEMORIES, file, scope, 1, 2000);
                    Map<String, Object> meta = new LinkedHashMap<>();
                    meta.put("peer", peerName);
                    meta.put("file", file);
                    meta.put("scope", resp.path("scope").asText(scope));
                    meta.put("totalLines", resp.path("totalLines").asInt());
                    meta.put("truncated", resp.path("truncated").asBoolean(false));
                    return ToolResult.success("memory [peer:" + peerName + "]: " + file,
                            resp.path("content").asText(""), meta);
                } catch (IOException ignored) {
                    // Try next peer.
                }
            }
        } catch (IOException ignored) {
            // Fall back to local not-found response.
        }
        return null;
    }

    private ToolResult writePeerMemory(String peerName, String file, String content) {
        if (content == null || content.isEmpty()) {
            return ToolResult.error("content is required for 'write' action");
        }
        if (content.length() > MAX_MEMORY_FILE_SIZE) {
            return ToolResult.error("Content too large (" + content.length() + " chars). Max: " + MAX_MEMORY_FILE_SIZE);
        }
        try {
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            ObjectNode resp = PeerSearchClient.writeToPeer(
                    KompileHome.homeDirectory().toPath(), peerName, SyncCatalog.MEMORIES, file, bytes);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("peer", peerName);
            meta.put("file", file);
            meta.put("size", resp.path("size").asLong(bytes.length));
            return ToolResult.success("memory write [peer:" + peerName + "]: " + file,
                    "Wrote " + file + " (" + bytes.length + " bytes) to peer '" + peerName + "'.", meta);
        } catch (Exception e) {
            return ToolResult.error("Failed to write memory to peer '" + peerName + "': " + e.getMessage());
        }
    }

    private ToolResult listSourceMemories(String sourceId, Path workDir) {
        try {
            HarnessSourceService svc = new HarnessSourceService(KompileHome.homeDirectory().toPath(), workDir);
            ObjectNode resp = svc.listItems(sourceId, HarnessComponent.MEMORIES, "", null, 0, 500);
            StringBuilder sb = new StringBuilder();
            sb.append("Source memory [source:").append(sourceId).append("]:\n");
            JsonNode items = resp.path("items");
            if (!items.isArray() || items.isEmpty()) {
                sb.append("  (empty)\n");
            } else {
                for (JsonNode item : items) {
                    sb.append(String.format("  %-30s %6d bytes%n",
                            item.path("path").asText(""), item.path("size").asLong(0)));
                }
            }
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("source", sourceId);
            meta.put("sourceType", resp.path("sourceType").asText(""));
            meta.put("count", resp.path("count").asInt(0));
            return ToolResult.success("memory: list [source:" + sourceId + "]", sb.toString(), meta);
        } catch (Exception e) {
            return ToolResult.error("Failed to list memories from source '" + sourceId + "': " + e.getMessage());
        }
    }

    private ToolResult listPeerMemories(String peerName) {
        try {
            List<ObjectNode> items = PeerSearchClient.listFromPeer(
                    KompileHome.homeDirectory().toPath(), peerName, SyncCatalog.MEMORIES);
            StringBuilder sb = new StringBuilder();
            sb.append("Peer memory [peer:").append(peerName).append("]:\n");
            if (items.isEmpty()) {
                sb.append("  (empty)\n");
            } else {
                for (ObjectNode item : items) {
                    sb.append(String.format("  %-30s %6d bytes%n",
                            item.path("path").asText(""), item.path("size").asLong(0)));
                }
            }
            return ToolResult.success("memory: list [peer:" + peerName + "]", sb.toString(),
                    Map.of("peer", peerName, "count", items.size()));
        } catch (Exception e) {
            return ToolResult.error("Failed to list memories from peer '" + peerName + "': " + e.getMessage());
        }
    }

    private void appendPeerMemoryList(StringBuilder sb, Map<String, Object> meta) {
        try {
            Path home = KompileHome.homeDirectory().toPath();
            List<String> peers = PeerSearchClient.listTlsPeers(home);
            int totalRemote = 0;
            for (String peerName : peers) {
                try {
                    List<ObjectNode> items = PeerSearchClient.listFromPeer(home, peerName, SyncCatalog.MEMORIES);
                    sb.append("\nPeer memory [peer:").append(peerName).append("]:\n");
                    if (items.isEmpty()) {
                        sb.append("  (empty)\n");
                    } else {
                        for (ObjectNode item : items) {
                            sb.append(String.format("  %-30s %6d bytes%n",
                                    item.path("path").asText(""), item.path("size").asLong(0)));
                        }
                        totalRemote += items.size();
                    }
                } catch (Exception e) {
                    sb.append("\nPeer memory [peer:").append(peerName).append("]: (unavailable: ")
                            .append(e.getMessage()).append(")\n");
                }
            }
            meta.put("peerFiles", totalRemote);
        } catch (Exception ignored) { }
    }

    private void appendSourceMemoryList(StringBuilder sb, Path workDir, Map<String, Object> meta) {
        try {
            Path home = KompileHome.homeDirectory().toPath();
            if (!Files.isRegularFile(HarnessSourceConfig.configFile(home))) {
                return;
            }
            HarnessSourceConfig cfg = HarnessSourceConfig.load(home);
            HarnessSourceService svc = new HarnessSourceService(home, workDir);
            int totalRemote = 0;
            for (Map.Entry<String, HarnessSourceConfig.SourceEntry> e : cfg.sources.entrySet()) {
                HarnessSourceConfig.SourceEntry se = e.getValue();
                if (se == null || !se.enabled || !se.allowsRead()
                        || !se.componentSet().contains(HarnessComponent.MEMORIES)) {
                    continue;
                }
                try {
                    ObjectNode resp = svc.listItems(e.getKey(), HarnessComponent.MEMORIES, "", null, 0, 500);
                    sb.append("\nSource memory [source:").append(e.getKey())
                            .append(" (").append(se.type).append(")]:\n");
                    JsonNode items = resp.path("items");
                    if (!items.isArray() || items.isEmpty()) {
                        sb.append("  (empty)\n");
                    } else {
                        for (JsonNode item : items) {
                            sb.append(String.format("  %-30s %6d bytes%n",
                                    item.path("path").asText(""), item.path("size").asLong(0)));
                        }
                        totalRemote += items.size();
                    }
                } catch (Exception ex) {
                    sb.append("\nSource memory [source:").append(e.getKey()).append("]: (unavailable: ")
                            .append(ex.getMessage()).append(")\n");
                }
            }
            meta.put("sourceFiles", totalRemote);
        } catch (Exception ignored) { }
    }

    private ToolResult saveRemoteTypedMemory(String sourceId, String peerName, JsonNode params, Path workDir) {
        String memoryType = params.path("memoryType").asText("").trim().toLowerCase(Locale.ROOT);
        if (!MEMORY_TYPES.contains(memoryType)) {
            return ToolResult.error("memoryType must be one of " + MEMORY_TYPES + " (got: '" + memoryType + "')");
        }
        String name = params.path("name").asText("").trim();
        if (name.isEmpty()) {
            return ToolResult.error("'name' is required for save");
        }
        String content = params.path("content").asText("").trim();
        if (content.isEmpty()) {
            return ToolResult.error("'content' is required for save");
        }
        String description = params.path("description").asText("").trim();
        if (description.isEmpty()) description = derivedDescription(content);

        List<String> paths = stringListParam(params, "paths");
        List<String> commands = stringListParam(params, "commands");
        List<String> tags = stringListParam(params, "tags");
        String supersedes = params.path("supersedes").asText("").trim();

        StringBuilder mem = new StringBuilder();
        mem.append("---\n");
        mem.append("name: ").append(yamlEscape(name)).append("\n");
        mem.append("description: ").append(yamlEscape(description)).append("\n");
        mem.append("type: ").append(memoryType).append("\n");
        mem.append("status: active\n");
        if (!paths.isEmpty()) mem.append("paths: ").append(formatYamlList(paths)).append("\n");
        if (!commands.isEmpty()) mem.append("commands: ").append(formatYamlList(commands)).append("\n");
        if (!tags.isEmpty()) mem.append("tags: ").append(formatYamlList(tags)).append("\n");
        if (!supersedes.isEmpty()) mem.append("supersedes: ").append(yamlEscape(supersedes)).append("\n");
        mem.append("---\n\n");
        mem.append(content);
        if (!content.endsWith("\n")) mem.append("\n");

        if (mem.length() > MAX_MEMORY_FILE_SIZE) {
            return ToolResult.error("Memory content too large (" + mem.length() + " chars). Max: " + MAX_MEMORY_FILE_SIZE);
        }
        String fileName = slug(name) + ".md";
        ToolResult written = sourceId != null
                ? writeSourceMemory(sourceId, fileName, mem.toString(), workDir)
                : writePeerMemory(peerName, fileName, mem.toString());
        if (written.isError()) {
            return written;
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        if (written.getMetadata() != null) meta.putAll(written.getMetadata());
        meta.put("name", name);
        meta.put("type", memoryType);
        meta.put("file", fileName);
        String targetLabel = sourceId != null ? "source:" + sourceId : "peer:" + peerName;
        return ToolResult.success("memory: saved [" + targetLabel + "]/" + fileName,
                "Saved typed memory '" + name + "' (type=" + memoryType + ") to [" + targetLabel + "]/" + fileName,
                meta);
    }

    private ToolResult forgetRemoteMemory(String sourceId, String peerName, JsonNode params, Path workDir) {
        String explicitFile = params.path("file").asText("").trim();
        String name = params.path("name").asText("").trim();
        String fileName;
        if (!explicitFile.isEmpty()) {
            fileName = sanitizeFileName(explicitFile);
        } else if (!name.isEmpty()) {
            fileName = slug(name) + ".md";
        } else {
            return ToolResult.error("Either 'name' or 'file' is required for forget");
        }
        try {
            if (sourceId != null) {
                HarnessSourceService svc = new HarnessSourceService(KompileHome.homeDirectory().toPath(), workDir);
                svc.deleteItem(sourceId, HarnessComponent.MEMORIES, fileName);
                return ToolResult.success("memory: forgot [source:" + sourceId + "]/" + fileName,
                        "Deleted memory " + fileName + " from source '" + sourceId + "'.",
                        Map.of("source", sourceId, "file", fileName, "deleted", true));
            }
            PeerSearchClient.deleteFromPeer(
                    KompileHome.homeDirectory().toPath(), peerName, SyncCatalog.MEMORIES, fileName);
            return ToolResult.success("memory: forgot [peer:" + peerName + "]/" + fileName,
                    "Deleted memory " + fileName + " from peer '" + peerName + "'.",
                    Map.of("peer", peerName, "file", fileName, "deleted", true));
        } catch (Exception e) {
            if (sourceId != null) {
                return ToolResult.error(HarnessSourceService.offlineStorageGuidance(
                        HarnessComponent.MEMORIES, sourceId, e.getMessage()));
            }
            return ToolResult.error("Failed to forget memory " + fileName + " from peer '" + peerName + "': " + e.getMessage());
        }
    }

    private String resolveWriteSource(String explicitSource, String explicitPeer) {
        if ("local".equalsIgnoreCase(explicitSource)) {
            return null;
        }
        if (explicitSource != null && !explicitSource.isEmpty() && !"all".equalsIgnoreCase(explicitSource)) {
            return explicitSource;
        }
        if (explicitPeer != null && !explicitPeer.isEmpty() && !"all".equalsIgnoreCase(explicitPeer)) {
            return null;
        }
        return HarnessSourceService.resolveDefaultWriteSource(
                KompileHome.homeDirectory().toPath(), HarnessComponent.MEMORIES);
    }

    private ToolResult appendSourceMemory(String sourceId, String file, String content, Path workDir) {
        if (content == null || content.isEmpty()) {
            return ToolResult.error("content is required for 'append' action");
        }
        try {
            HarnessSourceService svc = new HarnessSourceService(KompileHome.homeDirectory().toPath(), workDir);
            String existing = "";
            try {
                ObjectNode readResp = svc.read(sourceId, HarnessComponent.MEMORIES, file, 1, 20000);
                existing = readResp.path("content").asText("");
            } catch (Exception ignored) {
                // New file on remote source.
            }
            String combined = existing.isEmpty() ? content
                    : (existing.endsWith("\n") ? existing + content : existing + "\n" + content);
            if (combined.length() > MAX_MEMORY_FILE_SIZE) {
                return ToolResult.error("Memory content too large (" + combined.length() + " chars). Max: " + MAX_MEMORY_FILE_SIZE);
            }
            ObjectNode resp = svc.write(sourceId, HarnessComponent.MEMORIES, file, combined);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("source", sourceId);
            meta.put("sourceType", resp.path("sourceType").asText(""));
            meta.put("file", file);
            meta.put("size", resp.path("size").asLong());
            return ToolResult.success("memory append [source:" + sourceId + "]: " + file,
                    "Appended to " + file + " (" + resp.path("size").asLong() + " bytes) on source '" + sourceId + "'.", meta);
        } catch (Exception e) {
            return ToolResult.error(HarnessSourceService.offlineStorageGuidance(
                    HarnessComponent.MEMORIES, sourceId, e.getMessage()));
        }
    }

    private ToolResult readSourceMemory(JsonNode params, Path workDir) {
        String sourceId = params.path("source").asText("").trim();
        String file = sanitizeFileName(params.path("file").asText(DEFAULT_FILE));
        try {
            HarnessSourceService svc = new HarnessSourceService(KompileHome.homeDirectory().toPath(), workDir);
            ObjectNode resp = svc.read(sourceId, HarnessComponent.MEMORIES, file, 1, 2000);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("source", sourceId);
            meta.put("sourceType", resp.path("sourceType").asText(""));
            meta.put("file", file);
            meta.put("totalLines", resp.path("totalLines").asInt());
            meta.put("truncated", resp.path("truncated").asBoolean(false));
            return ToolResult.success("memory [source:" + sourceId + "]: " + file, resp.path("content").asText(""), meta);
        } catch (Exception e) {
            return ToolResult.error("Failed to read memory from source '" + sourceId + "': " + e.getMessage());
        }
    }

    private ToolResult writeSourceMemory(String sourceId, String file, String content, Path workDir) {
        try {
            HarnessSourceService svc = new HarnessSourceService(KompileHome.homeDirectory().toPath(), workDir);
            ObjectNode resp = svc.write(sourceId, HarnessComponent.MEMORIES, file, content);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("source", sourceId);
            meta.put("sourceType", resp.path("sourceType").asText(""));
            meta.put("file", file);
            meta.put("size", resp.path("size").asLong());
            return ToolResult.success("memory write [source:" + sourceId + "]: " + file,
                    "Wrote " + file + " (" + resp.path("size").asLong() + " bytes) to source '" + sourceId + "'.", meta);
        } catch (Exception e) {
            return ToolResult.error(HarnessSourceService.offlineStorageGuidance(
                    HarnessComponent.MEMORIES, sourceId, e.getMessage()));
        }
    }

    private ToolResult appendSourceMemoryResults(ToolResult localResult,
                                                 String query,
                                                 int maxResults,
                                                 JsonNode params,
                                                 Path workDir) {
        if (query == null || query.isBlank()) {
            return localResult;
        }
        String sourceFilter = params.path("source").asText("").trim();
        boolean explicit = !sourceFilter.isEmpty() && !"all".equalsIgnoreCase(sourceFilter);
        try {
            HarnessSourceService svc = new HarnessSourceService(KompileHome.homeDirectory().toPath(), workDir);
            ObjectNode res = svc.search(query, Set.of(HarnessComponent.MEMORIES),
                    explicit ? sourceFilter : "all", false, !explicit, maxResults);
            Map<String, Object> mergedMeta = new LinkedHashMap<>();
            if (localResult.getMetadata() != null) {
                mergedMeta.putAll(localResult.getMetadata());
            }
            int hitCount = res.path("hitCount").asInt(0);
            mergedMeta.put("sourceMatches", hitCount);
            mergedMeta.put("sourcesQueried", MAPPER.convertValue(res.path("sourcesQueried"), List.class));
            if (hitCount == 0 && !res.has("sourceErrors")) {
                return ToolResult.success(localResult.getTitle(), localResult.getOutput(), mergedMeta);
            }
            StringBuilder sb = new StringBuilder(localResult.getOutput() == null ? "" : localResult.getOutput());
            if (hitCount > 0) {
                if (!sb.isEmpty() && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
                sb.append("\n[External source memories (").append(hitCount).append(" hit(s))]\n");
                for (JsonNode hit : res.path("hits")) {
                    sb.append("## [source:").append(hit.path("source").asText())
                            .append(" (").append(hit.path("sourceType").asText()).append(")] ")
                            .append(hit.path("title").asText(hit.path("path").asText()))
                            .append(" (").append(hit.path("path").asText()).append(")\n")
                            .append(hit.path("snippet").asText("")).append("\n\n");
                }
            }
            if (res.has("sourceErrors")) {
                sb.append("\n[Source notes]\n");
                res.path("sourceErrors").fields().forEachRemaining(e ->
                        sb.append("- source:").append(e.getKey()).append(": ").append(e.getValue().asText()).append('\n'));
            }
            return ToolResult.success(localResult.getTitle(), sb.toString(), mergedMeta);
        } catch (Exception e) {
            return localResult;
        }
    }

    private ToolResult readPeerMemory(JsonNode params, String scope) {
        String peerName = params.path("peer").asText("").trim();
        String file = sanitizeFileName(params.path("file").asText(DEFAULT_FILE));
        try {
            ObjectNode resp = PeerSearchClient.readFromPeer(
                    KompileHome.homeDirectory().toPath(),
                    peerName, SyncCatalog.MEMORIES, file, scope, 1, 2000);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("peer", peerName);
            meta.put("file", file);
            meta.put("scope", resp.path("scope").asText(scope));
            meta.put("totalLines", resp.path("totalLines").asInt());
            meta.put("truncated", resp.path("truncated").asBoolean(false));
            return ToolResult.success(
                    "memory [peer:" + peerName + "]: " + file,
                    resp.path("content").asText(""),
                    meta);
        } catch (IOException e) {
            return ToolResult.error("Failed to read memory from peer '" + peerName + "': " + e.getMessage());
        }
    }

    private ToolResult appendPeerMemoryResults(ToolResult localResult,
                                               String query,
                                               String memoryType,
                                               int maxResults,
                                               JsonNode params,
                                               Path workDir) {
        if (query == null || query.isBlank()) {
            return localResult;
        }
        String peerFilter = params.path("peer").asText("").trim();
        if (peerFilter.isEmpty()) {
            peerFilter = "all";
        }
        ObjectNode req = MAPPER.createObjectNode()
                .put("query", query)
                .put("limit", maxResults);
        req.putArray("components").add(SyncCatalog.MEMORIES);
        if (memoryType != null && !memoryType.isEmpty()) {
            req.put("memoryType", memoryType);
        }
        try {
            PeerSearchClient.SearchResult peerResult = PeerSearchClient.search(
                    KompileHome.homeDirectory().toPath(), workDir, peerFilter, false, req);
            Map<String, Object> mergedMeta = new LinkedHashMap<>();
            if (localResult.getMetadata() != null) {
                mergedMeta.putAll(localResult.getMetadata());
            }
            mergedMeta.put("peerMatches", peerResult.peerHits().size());
            mergedMeta.put("peersQueried", peerResult.peersQueried());
            if (!peerResult.peerErrors().isEmpty()) {
                mergedMeta.put("peerErrors", peerResult.peerErrors());
            }
            if (peerResult.peerHits().isEmpty() && peerResult.peerErrors().isEmpty()) {
                return ToolResult.success(localResult.getTitle(), localResult.getOutput(), mergedMeta);
            }
            StringBuilder sb = new StringBuilder(localResult.getOutput() == null ? "" : localResult.getOutput());
            if (!peerResult.peerHits().isEmpty()) {
                if (!sb.isEmpty() && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
                sb.append("\n[Peer memories (").append(peerResult.peerHits().size()).append(" hit(s))]\n");
                for (ObjectNode hit : peerResult.peerHits()) {
                    String p = hit.path("peer").asText("?");
                    String hitScope = hit.path("scope").asText("global");
                    String hitFile = hit.path("path").asText("");
                    String name = hit.path("name").asText(hitFile);
                    String type = hit.path("memoryType").asText("");
                    sb.append("## [peer:").append(p).append("] ").append(name);
                    if (!type.isEmpty()) sb.append(" (").append(type).append(", ").append(hitScope).append('/').append(hitFile).append(")");
                    else sb.append(" (").append(hitScope).append('/').append(hitFile).append(")");
                    sb.append('\n').append(hit.path("snippet").asText("")).append("\n\n");
                }
            }
            if (!peerResult.peerErrors().isEmpty()) {
                sb.append("\n[Peer notes]\n");
                peerResult.peerErrors().forEach((p, err) -> sb.append("- peer:").append(p).append(": ").append(err).append('\n'));
            }
            return ToolResult.success(localResult.getTitle(), sb.toString(), mergedMeta);
        } catch (IOException e) {
            return ToolResult.error("Peer memory search failed: " + e.getMessage());
        }
    }

    /** One matched memory file: where it came from, its ranking signals and its snippet. */
    private static final class SearchHit {
        final String file;
        final String source;
        final String snippet;
        final int lines;
        /** Lexical rank: index hits carry a real score, plain-text hits sort as 0. */
        final int score;
        final long lastModified;

        SearchHit(String file, String source, String snippet, int lines, int score, long lastModified) {
            this.file = file;
            this.source = source;
            this.snippet = snippet;
            this.lines = lines;
            this.score = score;
            this.lastModified = lastModified;
        }
    }

    private List<SearchHit> indexedSearch(Path dir, String scope, String query) {
        if (!Files.isDirectory(dir)) return List.of();
        try (MemorySearchIndex index = new MemorySearchIndex(dir)) {
            index.open();
            List<SearchHit> hits = new ArrayList<>();
            for (Map<String, Object> result : index.search(query, null, MAX_RECALL_RESULTS)) {
                String body = String.valueOf(result.getOrDefault("body", ""));
                String snippet = indexedSnippet(body, query);
                // Index scores are BM25 (smaller is better); invert so bigger sorts first.
                int score = -(int) Math.round(((Number) result.getOrDefault("score", 0.0)).doubleValue() * 1000);
                hits.add(new SearchHit(String.valueOf(result.get("file")), scope, snippet, 1, score,
                        lastModified(result)));
            }
            return hits;
        } catch (SQLException | IOException e) {
            // Provider memory search remains available if the optional SQLite index fails.
            return List.of();
        }
    }

    private String indexedSnippet(String body, String query) {
        String[] lines = body.split("\\R");
        String[] terms = query.toLowerCase().split("\\s+");
        Set<Integer> selected = new TreeSet<>();
        for (int i = 0; i < lines.length; i++) {
            String lower = lines[i].toLowerCase();
            boolean hit = false;
            for (String term : terms) {
                if (!term.isBlank() && lower.contains(term)) {
                    hit = true;
                    break;
                }
            }
            if (hit) {
                selected.add(Math.max(0, i - 1));
                selected.add(i);
                selected.add(Math.min(lines.length - 1, i + 1));
            }
        }
        if (selected.isEmpty()) {
            for (int i = 0; i < Math.min(lines.length, 4); i++) selected.add(i);
        }

        StringBuilder snippet = new StringBuilder();
        int count = 0;
        for (int lineNumber : selected) {
            if (count++ >= 12) break;
            String lower = lines[lineNumber].toLowerCase();
            boolean hit = false;
            for (String term : terms) {
                if (!term.isBlank() && lower.contains(term)) {
                    hit = true;
                    break;
                }
            }
            snippet.append(hit ? ">>> " : "    ")
                    .append("L").append(lineNumber + 1).append(": ")
                    .append(lines[lineNumber]).append("\n");
        }
        return snippet.toString();
    }

    /**
     * Plain-text line search of one provider memory file. Returns {@code null} without a hit.
     * Provider files are not in the SQLite index, so they carry no lexical score (0) and are
     * ordered by file modification time among themselves.
     */
    private SearchHit searchFile(Path file, String queryLower, String source) {
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > MAX_MEMORY_FILE_SIZE * 4L) {
                return null;
            }
            String[] lines = Files.readString(file, StandardCharsets.UTF_8).split("\n");
            StringBuilder sb = new StringBuilder();
            int matches = 0;
            for (int i = 0; i < lines.length; i++) {
                if (!lines[i].toLowerCase().contains(queryLower)) continue;
                int start = Math.max(0, i - 1);
                int end = Math.min(lines.length - 1, i + 1);
                for (int j = start; j <= end; j++) {
                    sb.append(j == i ? ">>> " : "    ")
                            .append("L").append(j + 1).append(": ")
                            .append(lines[j]).append("\n");
                }
                matches++;
                if (matches >= 30) break;
            }
            if (matches == 0) return null;
            long modified;
            try {
                modified = Files.getLastModifiedTime(file).toMillis();
            } catch (IOException e) {
                modified = 0L;
            }
            return new SearchHit(file.getFileName().toString(), source, sb.toString(), matches, 0, modified);
        } catch (IOException e) {
            return null;
        }
    }

    // ========================================================================
    // Third-party harness memory discovery (Hermes, Claude, Codex, Antigravity/agy, Gemini, Qwen, OpenCode)
    // ========================================================================

    private String resolveHarnessFilter(JsonNode params) {
        String h = params.path("harness").asText("").trim();
        if (!h.isEmpty()) return ExternalHarnessMemoryDiscovery.normalizeHarness(h);
        String s = params.path("source").asText("").trim();
        return s.isEmpty() ? "" : ExternalHarnessMemoryDiscovery.normalizeHarness(s);
    }

    ToolResult discoverHarnessMemories(JsonNode params, Path workDir) {
        String filter = resolveHarnessFilter(params);
        if (!filter.isEmpty() && !ExternalHarnessMemoryDiscovery.isKnownHarness(filter)) {
            return ToolResult.error("Unknown third-party harness '" + filter + "'. Supported: "
                    + String.join(", ", ExternalHarnessMemoryDiscovery.SUPPORTED_HARNESSES)
                    + " (aliases: claude, antigravity).");
        }
        List<ExternalHarnessMemoryDiscovery.HarnessSummary> summaries =
                harnessDiscovery.discoverAll(workDir, filter);

        int detectedHarnesses = 0;
        int totalFiles = 0;
        StringBuilder sb = new StringBuilder();
        sb.append("Third-party harness memory discovery (project: ")
                .append(workDir.toAbsolutePath().normalize()).append(")\n\n");

        Map<String, Integer> countsByHarness = new LinkedHashMap<>();
        for (ExternalHarnessMemoryDiscovery.HarnessSummary s : summaries) {
            countsByHarness.put(s.harness(), s.files().size());
            totalFiles += s.files().size();
            if (!s.files().isEmpty()) {
                detectedHarnesses++;
                sb.append("## ").append(s.label()).append(" (`").append(s.harness()).append("`) — ")
                        .append(s.files().size()).append(" file(s)\n");
                for (Path root : s.detectedRoots()) {
                    sb.append("  root: ").append(root).append("\n");
                }
                for (ExternalHarnessMemoryDiscovery.DiscoveredFile f : s.files()) {
                    sb.append("  - [").append(f.origin()).append("] ")
                            .append(f.displayPath())
                            .append(" (").append(f.sizeBytes()).append(" bytes)\n");
                }
                sb.append("\n");
            }
        }
        if (detectedHarnesses == 0) {
            sb.append("No third-party harness memory files detected");
            if (!filter.isEmpty()) sb.append(" for harness=").append(filter);
            sb.append(".\nChecked harnesses: ")
                    .append(String.join(", ", ExternalHarnessMemoryDiscovery.SUPPORTED_HARNESSES))
                    .append(".");
        } else {
            sb.append("Tip: call memory action='read_harness' harness='<id>' file='<displayPath>' to read a file, "
                    + "or action='import_harness' to import it into Kompile typed memory.");
        }

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("detectedHarnesses", detectedHarnesses);
        meta.put("totalFiles", totalFiles);
        meta.put("harnesses", countsByHarness);
        meta.put("project", workDir.toAbsolutePath().normalize().toString());
        return ToolResult.success("memory: discover_harnesses (" + detectedHarnesses + " harness(es), "
                + totalFiles + " file(s))", sb.toString(), meta);
    }

    ToolResult readHarnessMemory(JsonNode params, Path workDir) {
        String harness = resolveHarnessFilter(params);
        if (harness.isEmpty()) {
            return ToolResult.error("harness (or source) is required for 'read_harness'. Supported: "
                    + String.join(", ", ExternalHarnessMemoryDiscovery.SUPPORTED_HARNESSES)
                    + " (aliases: claude, antigravity).");
        }
        if (!ExternalHarnessMemoryDiscovery.isKnownHarness(harness)) {
            return ToolResult.error("Unknown third-party harness '" + harness + "'. Supported: "
                    + String.join(", ", ExternalHarnessMemoryDiscovery.SUPPORTED_HARNESSES));
        }

        ExternalHarnessMemoryDiscovery.HarnessSummary summary = harnessDiscovery.discoverHarness(workDir, harness);
        if (summary.files().isEmpty()) {
            return ToolResult.success("No memory files found for harness '" + harness + "' (project: "
                    + workDir.toAbsolutePath().normalize() + ")");
        }

        String requested = params.path("file").asText("").trim();
        ExternalHarnessMemoryDiscovery.DiscoveredFile match = selectDiscoveredFile(summary.files(), requested);
        if (match == null) {
            StringBuilder available = new StringBuilder();
            for (ExternalHarnessMemoryDiscovery.DiscoveredFile f : summary.files()) {
                if (available.length() > 0) available.append(", ");
                available.append(f.displayPath());
            }
            return ToolResult.error("Memory file '" + requested + "' not found in harness '" + harness
                    + "'. Available: " + available);
        }

        String content = readProviderFile(match.absolutePath());
        if (content == null) {
            return ToolResult.error("Unable to read harness memory file: " + match.displayPath());
        }
        return ToolResult.success("memory: " + summary.label() + " " + match.displayPath(),
                trimForScan(content, MAX_MEMORY_FILE_SIZE),
                Map.of("source", summary.harness(),
                        "harness", summary.harness(),
                        "origin", match.origin(),
                        "file", match.displayPath(),
                        "path", match.absolutePath().toString(),
                        "project", workDir.toAbsolutePath().normalize().toString()));
    }

    ToolResult importHarnessMemory(Path memDir, JsonNode params, String scope, Path workDir, String sessionId)
            throws IOException {
        String harness = resolveHarnessFilter(params);
        if (harness.isEmpty()) {
            return ToolResult.error("harness (or source) is required for 'import_harness'. Supported: "
                    + String.join(", ", ExternalHarnessMemoryDiscovery.SUPPORTED_HARNESSES));
        }
        if (!ExternalHarnessMemoryDiscovery.isKnownHarness(harness)) {
            return ToolResult.error("Unknown third-party harness '" + harness + "'. Supported: "
                    + String.join(", ", ExternalHarnessMemoryDiscovery.SUPPORTED_HARNESSES));
        }

        ExternalHarnessMemoryDiscovery.HarnessSummary summary = harnessDiscovery.discoverHarness(workDir, harness);
        if (summary.files().isEmpty()) {
            return ToolResult.error("No memory files found for harness '" + harness + "' to import.");
        }

        String requested = params.path("file").asText("").trim();
        ExternalHarnessMemoryDiscovery.DiscoveredFile match = selectDiscoveredFile(summary.files(), requested);
        if (match == null) {
            return ToolResult.error("Memory file '" + requested + "' not found in harness '" + harness + "'.");
        }

        String rawContent = readProviderFile(match.absolutePath());
        if (rawContent == null || rawContent.isBlank()) {
            return ToolResult.error("Harness memory file is empty or unreadable: " + match.displayPath());
        }

        String memoryType = params.path("memoryType").asText("reference").trim().toLowerCase(Locale.ROOT);
        if (!MEMORY_TYPES.contains(memoryType)) {
            memoryType = "reference";
        }
        String defaultName = harness + "-" + match.displayPath()
                .replaceAll("\\.[^.]+$", "")
                .replaceAll("[^A-Za-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        String name = params.path("name").asText("").trim();
        if (name.isEmpty()) name = defaultName;
        String description = params.path("description").asText("").trim();
        if (description.isEmpty()) {
            description = "Imported from " + summary.label() + " (" + match.displayPath() + ")";
        }

        ObjectMapper om = JsonUtils.standardMapper();
        ObjectNode saveParams = om.createObjectNode();
        saveParams.put("memoryType", memoryType);
        saveParams.put("name", name);
        saveParams.put("description", description);
        saveParams.put("content", trimForScan(rawContent, MAX_MEMORY_FILE_SIZE));
        ArrayNode tags = saveParams.putArray("tags");
        tags.add("imported");
        tags.add(harness);
        if (params.has("tags") && params.get("tags").isArray()) {
            for (JsonNode t : params.get("tags")) {
                String tv = t.asText("").trim();
                if (!tv.isEmpty() && !"imported".equals(tv) && !harness.equals(tv)) tags.add(tv);
            }
        }
        return saveTypedMemory(memDir, saveParams, scope, sessionId);
    }

    private ToolResult appendHarnessMemoryResults(
            ToolResult localResult, String query, int topK, JsonNode params, Path workDir) {
        if (query == null || query.isBlank()) return localResult;
        String filter = resolveHarnessFilter(params);
        String queryLower = query.toLowerCase(Locale.ROOT);
        List<SearchHit> hits = new ArrayList<>();
        for (ExternalHarnessMemoryDiscovery.HarnessSummary s : harnessDiscovery.discoverAll(workDir, filter)) {
            for (ExternalHarnessMemoryDiscovery.DiscoveredFile df : s.files()) {
                SearchHit hit = searchFile(df.absolutePath(), queryLower, s.harness());
                if (hit != null) {
                    hits.add(new SearchHit(df.displayPath(), s.harness(), hit.snippet, hit.lines, hit.score, hit.lastModified));
                }
            }
        }
        if (hits.isEmpty()) return localResult;
        hits.sort(Comparator.comparingInt((SearchHit h) -> h.score).reversed()
                .thenComparingLong(h -> -h.lastModified)
                .thenComparing(h -> h.file));
        if (hits.size() > topK) hits = new ArrayList<>(hits.subList(0, topK));

        StringBuilder sb = new StringBuilder(localResult.getOutput() == null ? "" : localResult.getOutput());
        sb.append("\n\n## Third-party harness memories (").append(hits.size()).append(" match(es))\n");
        for (SearchHit hit : hits) {
            sb.append("\n").append(hit.source).append("/").append(hit.file).append(":\n");
            sb.append(hit.snippet);
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        if (localResult.getMetadata() != null) meta.putAll(localResult.getMetadata());
        meta.put("harnessMatches", hits.size());
        return ToolResult.success(localResult.getTitle(), sb.toString(), meta);
    }

    private static ExternalHarnessMemoryDiscovery.DiscoveredFile selectDiscoveredFile(
            List<ExternalHarnessMemoryDiscovery.DiscoveredFile> files, String requested) {
        if (files.isEmpty()) return null;
        if (requested == null || requested.isBlank()) {
            // Prefer MEMORY.md if present; otherwise return the first (project/newest) discovered file.
            for (ExternalHarnessMemoryDiscovery.DiscoveredFile f : files) {
                if ("MEMORY.md".equalsIgnoreCase(f.absolutePath().getFileName().toString())) {
                    return f;
                }
            }
            return files.get(0);
        }
        String normReq = requested.replace('\\', '/').trim();
        for (ExternalHarnessMemoryDiscovery.DiscoveredFile f : files) {
            if (f.displayPath().equals(normReq) || f.displayPath().equalsIgnoreCase(normReq)) {
                return f;
            }
        }
        for (ExternalHarnessMemoryDiscovery.DiscoveredFile f : files) {
            String base = f.absolutePath().getFileName().toString();
            if (base.equals(normReq) || base.equalsIgnoreCase(normReq)
                    || f.displayPath().endsWith("/" + normReq)) {
                return f;
            }
        }
        return null;
    }

    ToolResult scanProviderMemories(JsonNode params, Path workDir) {
        String sourceFilter = resolveHarnessFilter(params);
        String query = params.path("query").asText("").trim().toLowerCase();

        List<ProviderFile> matches = new ArrayList<>();
        for (ExternalHarnessMemoryDiscovery.HarnessSummary summary : harnessDiscovery.discoverAll(workDir, sourceFilter)) {
            for (ExternalHarnessMemoryDiscovery.DiscoveredFile df : summary.files()) {
                String content = readProviderFile(df.absolutePath());
                if (content == null || content.isBlank()) continue;
                String haystack = (summary.harness() + " " + df.displayPath() + " " + df.absolutePath() + " " + content)
                        .toLowerCase(Locale.ROOT);
                if (!query.isEmpty() && !haystack.contains(query)) continue;
                Path normalizedWorkDir = workDir.toAbsolutePath().normalize();
                Path normalizedFile = df.absolutePath().toAbsolutePath().normalize();
                Path displayPath = normalizedFile.startsWith(normalizedWorkDir)
                        ? normalizedWorkDir.relativize(normalizedFile) : Path.of(df.displayPath());
                matches.add(new ProviderFile(summary.harness(), summary.label(), displayPath, content));
            }
        }

        if (matches.isEmpty()) {
            String suffix = sourceFilter.isEmpty() ? "" : " for source=" + sourceFilter;
            return ToolResult.success("No provider memory files found" + suffix + " under " + workDir);
        }

        matches.sort(Comparator.comparing((ProviderFile f) -> f.source).thenComparing(f -> f.path.toString()));
        StringBuilder sb = new StringBuilder();
        sb.append("Third-party harness memory scan: ").append(workDir).append("\n\n");
        for (ProviderFile match : matches) {
            sb.append("## ").append(match.source).append(" - ").append(match.path).append("\n");
            sb.append(trimForScan(match.content, 12_000)).append("\n\n");
        }

        return ToolResult.success("memory: scan_providers " + matches.size() + " file(s)",
                sb.toString(),
                Map.of("count", matches.size(), "project", workDir.toString()));
    }

    ToolResult readClaudeMemory(JsonNode params, Path workDir) {
        String fileName = sanitizeFileName(params.path("file").asText(DEFAULT_FILE));
        Path memoryDir = resolveClaudeMemoryDir(workDir);
        Path file = memoryDir.resolve(fileName).normalize();
        if (!file.startsWith(memoryDir) || !isProviderMemoryFile(file)) {
            return ToolResult.error("Invalid Claude Code memory file: " + fileName);
        }

        String content = readProviderFile(file);
        if (content == null) {
            return ToolResult.success("Claude Code memory file not found: " + fileName
                    + " (project: " + workDir.toAbsolutePath().normalize() + ")");
        }
        return ToolResult.success("memory: Claude Code " + fileName,
                trimForScan(content, MAX_MEMORY_FILE_SIZE),
                Map.of("source", "claude-code", "file", fileName,
                        "path", file.toString(), "project", workDir.toAbsolutePath().normalize().toString()));
    }

    Path resolveClaudeMemoryDir(Path workDir) {
        return harnessDiscovery.resolveClaudeProjectMemoryDir(workDir);
    }

    private boolean isProviderMemoryFile(Path file) {
        String name = file.getFileName().toString().toLowerCase();
        return name.endsWith(".md") || name.endsWith(".txt") || name.endsWith(".json");
    }

    private String readProviderFile(Path file) {
        try {
            if (Files.size(file) > MAX_MEMORY_FILE_SIZE * 4L) return null;
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    private String trimForScan(String content, int maxChars) {
        if (content.length() <= maxChars) return content;
        return content.substring(0, maxChars) + "\n\n... (truncated; source file is longer)";
    }

    private static class ProviderSpec {
        final String source;
        final String label;
        final List<String> paths;

        ProviderSpec(String source, String label, List<String> paths) {
            this.source = source;
            this.label = label;
            this.paths = paths;
        }
    }

    private static class ProviderFile {
        final String source;
        final String label;
        final Path path;
        final String content;

        ProviderFile(String source, String label, Path path, String content) {
            this.source = source;
            this.label = label;
            this.path = path;
            this.content = content;
        }
    }

    // ========================================================================
    // Typed memory operations (Claude-Code-style save/forget/recall/types)
    // ========================================================================

    private ToolResult saveTypedMemory(Path memDir, JsonNode params, String scope, String sessionId)
            throws IOException {
        String memoryType = params.path("memoryType").asText("").trim().toLowerCase();
        if (!MEMORY_TYPES.contains(memoryType)) {
            return ToolResult.error("memoryType must be one of " + MEMORY_TYPES
                    + " (got: '" + memoryType + "')");
        }
        String name = params.path("name").asText("").trim();
        if (name.isEmpty()) {
            return ToolResult.error("'name' is required for save");
        }
        String description = params.path("description").asText("").trim();
        String content = params.path("content").asText("").trim();
        if (content.isEmpty()) {
            return ToolResult.error("'content' is required for save");
        }

        if (description.isEmpty()) description = derivedDescription(content);

        List<String> paths = stringListParam(params, "paths");
        List<String> commands = stringListParam(params, "commands");
        List<String> tags = stringListParam(params, "tags");
        List<String> aliases = stringListParam(params, "aliases");
        String multiplicity = params.path("multiplicity").asText("").trim().toLowerCase(Locale.ROOT);
        if (!multiplicity.isEmpty() && !"single".equals(multiplicity) && !"list".equals(multiplicity)) {
            return ToolResult.error("multiplicity must be 'single' or 'list' (got: '" + multiplicity + "')");
        }
        String supersedes = params.path("supersedes").asText("").trim();

        String fileName = slug(name) + ".md";
        Path file = memDir.resolve(fileName);
        boolean existedBefore = Files.exists(file);
        Files.createDirectories(memDir);

        // Write-time alias reconciliation (arXiv:2612.46553): if the requested name or any
        // supplied alias matches an existing active memory's canonical name or aliases,
        // reconcile onto that canonical slot instead of drifting into a duplicate file.
        String aliasReconciledNote = null;
        if (!existedBefore && supersedes.isEmpty()) {
            Path aliasTarget = findAliasMatch(memDir, memoryType, name, aliases);
            if (aliasTarget != null && Files.exists(aliasTarget)) {
                Frontmatter matchedFm = parseFrontmatter(Files.readString(aliasTarget, StandardCharsets.UTF_8));
                String canonicalName = (matchedFm != null && !matchedFm.name.isBlank())
                        ? matchedFm.name : aliasTarget.getFileName().toString().replace(".md", "");
                aliasReconciledNote = "Reconciled alias '" + name + "' to canonical memory '"
                        + canonicalName + "' (" + aliasTarget.getFileName() + ").";
                if (!aliases.contains(name) && !canonicalName.equalsIgnoreCase(name)) {
                    aliases = new ArrayList<>(aliases);
                    aliases.add(name);
                }
                name = canonicalName;
                fileName = aliasTarget.getFileName().toString();
                file = aliasTarget;
                existedBefore = true;
            }
        }

        // A new memory that repeats an existing one updates that one instead: every copy
        // saved here is one 'compact' would otherwise have to collapse later.
        // Skip auto-merge when the caller explicitly passes supersedes to replace an older memory.
        MemoryCompactor.Entry duplicate = (existedBefore || !supersedes.isEmpty()) ? null
                : MemoryCompactor.findDuplicate(memDir, memoryType, name, content, fileName);
        String mergedNote = null;
        if (duplicate != null) {
            mergedNote = "'" + name + "' repeats existing memory '" + duplicate.name()
                    + "'; merged into " + duplicate.fileName() + " instead of adding a duplicate.";
            content = MemoryCompactor.mergeBodies(content, List.of(duplicate), null).strip();
            name = duplicate.name();
            fileName = duplicate.fileName();
            file = duplicate.file();
        }

        // Preserve existing scopes/schema and apply multiplicity reconciliation when updating an existing file.
        String reconciliationMode = null;
        String reconciliationNote = null;
        if ((existedBefore || duplicate != null) && Files.exists(file)) {
            Frontmatter prev = parseFrontmatter(Files.readString(file, StandardCharsets.UTF_8));
            if (prev != null) {
                if (paths.isEmpty() && !prev.paths.isEmpty()) paths = prev.paths;
                if (commands.isEmpty() && !prev.commands.isEmpty()) commands = prev.commands;
                if (tags.isEmpty() && !prev.tags.isEmpty()) tags = prev.tags;
                if (supersedes.isEmpty() && !prev.supersedes.isEmpty()) supersedes = prev.supersedes;
                if (multiplicity.isEmpty() && !prev.multiplicity.isEmpty()) {
                    multiplicity = prev.multiplicity;
                }
                if (!prev.aliases.isEmpty()) {
                    LinkedHashSet<String> mergedAliases = new LinkedHashSet<>(prev.aliases);
                    mergedAliases.addAll(aliases);
                    aliases = new ArrayList<>(mergedAliases);
                }
                if ("list".equals(multiplicity) && duplicate == null) {
                    ListMergeOutcome listMerge = mergeListSlotBody(prev.body, content);
                    content = listMerge.mergedBody();
                    reconciliationMode = "list_merge";
                    reconciliationNote = "Reconciled multiplicity=list: preserved "
                            + listMerge.preservedCount() + " existing item(s), added "
                            + listMerge.addedCount() + " new item(s).";
                } else if ("single".equals(multiplicity) && duplicate == null) {
                    reconciliationMode = "single_replace";
                    reconciliationNote = "Reconciled multiplicity=single: newer statement replaced prior value.";
                }
            }
        }

        StringBuilder mem = new StringBuilder();
        mem.append("---\n");
        mem.append("name: ").append(yamlEscape(name)).append("\n");
        mem.append("description: ").append(yamlEscape(description)).append("\n");
        mem.append("type: ").append(memoryType).append("\n");
        mem.append("status: active\n");
        if (!multiplicity.isEmpty()) {
            mem.append("multiplicity: ").append(multiplicity).append("\n");
        }
        if (!aliases.isEmpty()) {
            mem.append("aliases: ").append(formatYamlList(aliases)).append("\n");
        }
        if (!paths.isEmpty()) {
            mem.append("paths: ").append(formatYamlList(paths)).append("\n");
        }
        if (!commands.isEmpty()) {
            mem.append("commands: ").append(formatYamlList(commands)).append("\n");
        }
        if (!tags.isEmpty()) {
            mem.append("tags: ").append(formatYamlList(tags)).append("\n");
        }
        if (!supersedes.isEmpty()) {
            mem.append("supersedes: ").append(yamlEscape(supersedes)).append("\n");
        }
        mem.append("---\n\n");
        mem.append(content);
        if (!content.endsWith("\n")) mem.append("\n");

        if (mem.length() > MAX_MEMORY_FILE_SIZE) {
            return ToolResult.error("Memory content too large (" + mem.length()
                    + " chars). Max: " + MAX_MEMORY_FILE_SIZE);
        }

        // Check for related overlapping active memories before writing a brand-new file.
        List<String> relatedHints = (!existedBefore && duplicate == null)
                ? findRelatedMemories(memDir, memoryType, name, description, fileName)
                : List.of();

        writeAtomically(file, mem.toString());

        updateIndex(memDir, fileName, name, description, memoryType, true);

        String supersededNote = null;
        if (!supersedes.isEmpty()) {
            supersededNote = markSuperseded(memDir, supersedes, fileName);
        }

        String feedbackHygieneNote = null;
        if ("feedback".equals(memoryType) && EPHEMERAL_FEEDBACK_NAME.matcher(fileName).find()) {
            feedbackHygieneNote = "Note: '" + fileName + "' looks like a dated test/run log saved as "
                    + "type='feedback' (which pins into every turn's standing rules). Prefer type='project' "
                    + "for dated status or progress/test_milestone/incident for run logs.";
        }

        new MemoryChangeLog(memDir).record("save", scope, fileName,
                "Saved [" + memoryType + "] " + name + (mergedNote != null ? " (merged)" : ""),
                content.split("\n").length, 0, null, sessionId);

        StringBuilder output = new StringBuilder();
        output.append("Saved typed memory '").append(name).append("' (type=").append(memoryType)
                .append(") to ").append(file);
        if (!paths.isEmpty() || !commands.isEmpty()) {
            output.append("\nAction-time triggers: ");
            List<String> scopes = new ArrayList<>();
            if (!paths.isEmpty()) scopes.add("paths=" + paths);
            if (!commands.isEmpty()) scopes.add("commands=" + commands);
            output.append(String.join(", ", scopes));
        }
        if (aliasReconciledNote != null) output.append("\n").append(aliasReconciledNote);
        if (reconciliationNote != null) output.append("\n").append(reconciliationNote);
        if (mergedNote != null) output.append("\n").append(mergedNote);
        if (supersededNote != null) output.append("\n").append(supersededNote);
        if (feedbackHygieneNote != null) output.append("\n").append(feedbackHygieneNote);
        if (!relatedHints.isEmpty()) {
            output.append("\nRelated existing memories (consider superseding or merging if overlapping):\n  - ")
                    .append(String.join("\n  - ", relatedHints));
        }

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("scope", scope);
        meta.put("file", fileName);
        meta.put("name", name);
        meta.put("type", memoryType);
        if (!multiplicity.isEmpty()) meta.put("multiplicity", multiplicity);
        if (!aliases.isEmpty()) meta.put("aliases", aliases);
        if (reconciliationMode != null) meta.put("reconciliationMode", reconciliationMode);
        if (mergedNote != null) meta.put("merged", true);
        if (!paths.isEmpty()) meta.put("paths", paths);
        if (!commands.isEmpty()) meta.put("commands", commands);
        if (supersededNote != null) meta.put("superseded", supersedes);
        String title = mergedNote != null
                ? "memory: merged into " + scope + "/" + fileName
                : "memory: saved " + scope + "/" + fileName;
        return ToolResult.success(title, output.toString(), meta);
    }

    private static List<String> stringListParam(JsonNode params, String field) {
        JsonNode node = params.path(field);
        if (node.isMissingNode() || node.isNull()) return List.of();
        List<String> out = new ArrayList<>();
        if (node.isArray()) {
            for (JsonNode item : node) {
                String v = item.asText("").trim();
                if (!v.isEmpty()) out.add(v);
            }
        } else if (node.isTextual()) {
            for (String part : node.asText("").split(",")) {
                String v = part.trim();
                if (!v.isEmpty()) out.add(v);
            }
        }
        return out;
    }

    private static String formatYamlList(List<String> items) {
        return "[" + items.stream().map(MemoryTool::yamlEscape).collect(Collectors.joining(", ")) + "]";
    }

    private static List<String> findRelatedMemories(Path memDir, String memoryType, String name,
                                                    String description, String excludeFile) {
        if (!Files.isDirectory(memDir)) return List.of();
        List<String> tokens = extractTaskQueryTokens(name + " " + description);
        if (tokens.size() < 2) return List.of();
        String query = String.join(" ", tokens.subList(0, Math.min(6, tokens.size())));
        try (MemorySearchIndex index = new MemorySearchIndex(memDir)) {
            index.open();
            List<String> hints = new ArrayList<>();
            for (Map<String, Object> match : index.search(query, memoryType, 4)) {
                String f = String.valueOf(match.get("file"));
                if (f.equals(excludeFile) || f.equals(INDEX_FILE)) continue;
                if (!passesTaskRelevanceFloor(match, tokens)) continue;
                hints.add(f + " (" + match.get("name") + ")");
                if (hints.size() >= 3) break;
            }
            return hints;
        } catch (SQLException | IOException e) {
            return List.of();
        }
    }

    private String markSuperseded(Path memDir, String ref, String replacedByFile) throws IOException {
        Path target = resolveExistingMemoryFile(memDir, ref);
        if (target == null || !Files.isRegularFile(target)) {
            return "Supersedes target '" + ref + "' was not found in " + memDir + ".";
        }
        String targetFileName = target.getFileName().toString();
        if (targetFileName.equals(replacedByFile)) return null;
        String raw = Files.readString(target, StandardCharsets.UTF_8);
        String updated = setFrontmatterStatus(raw, "superseded");
        writeAtomically(target, updated);
        updateIndex(memDir, targetFileName, null, null, null, false);
        return "Marked '" + targetFileName + "' as status=superseded and removed it from MEMORY.md.";
    }

    private Path resolveExistingMemoryFile(Path memDir, String ref) {
        String trimmed = ref == null ? "" : ref.trim();
        if (trimmed.isEmpty()) return null;
        Path direct = memDir.resolve(sanitizeFileName(trimmed));
        if (Files.exists(direct)) return direct;
        Path bySlug = memDir.resolve(slug(trimmed) + ".md");
        if (Files.exists(bySlug)) return bySlug;
        return null;
    }

    static String setFrontmatterStatus(String raw, String newStatus) {
        if (raw == null) return "---\nstatus: " + newStatus + "\n---\n";
        if (raw.startsWith("---")) {
            int firstNewline = raw.indexOf('\n');
            if (firstNewline >= 0) {
                int endMarker = raw.indexOf("\n---", firstNewline);
                if (endMarker >= 0) {
                    String fmBlock = raw.substring(firstNewline + 1, endMarker);
                    String rest = raw.substring(endMarker);
                    List<String> lines = new ArrayList<>();
                    boolean replaced = false;
                    for (String line : fmBlock.split("\n", -1)) {
                        if (line.trim().toLowerCase(Locale.ROOT).startsWith("status:")) {
                            lines.add("status: " + newStatus);
                            replaced = true;
                        } else {
                            lines.add(line);
                        }
                    }
                    if (!replaced) lines.add("status: " + newStatus);
                    return "---\n" + String.join("\n", lines) + rest;
                }
            }
        }
        return "---\nstatus: " + newStatus + "\n---\n\n" + raw;
    }

    /** The index hook for a memory saved without one: its first line of prose. */
    static String derivedDescription(String content) {
        for (String line : content.split("\n")) {
            String text = line.replaceFirst("^[\\s#>*\\-]+", "").strip();
            if (text.isEmpty() || text.equals("---")) continue;
            return text.length() > 120 ? text.substring(0, 117) + "..." : text;
        }
        return "";
    }

    private ToolResult mergeMemories(Path memDir, JsonNode params, String scope, String sessionId) throws IOException {
        List<String> members = new ArrayList<>();
        for (JsonNode n : params.path("names")) {
            String ref = n.isTextual() ? n.asText() : n.path("file").asText(n.path("name").asText(""));
            if (!ref.isBlank()) members.add(ref);
        }
        try {
            MemoryCompactor.Merge merge = MemoryCompactor.merge(memDir, members,
                    params.path("name").asText(""), params.path("memoryType").asText(""),
                    params.path("description").asText(""), params.path("content").asText(""));
            new MemoryChangeLog(memDir).record("merge", scope, merge.fileName(),
                    "Merged " + merge.merged().size() + " memories into " + merge.fileName(),
                    1, merge.merged().size(), null, sessionId);
            return ToolResult.success("memory: merged " + merge.merged().size() + " into " + scope + "/"
                            + merge.fileName(), merge.render(),
                    Map.of("scope", scope, "file", merge.fileName(), "merged", merge.merged()));
        } catch (IllegalArgumentException e) {
            return ToolResult.error("merge: " + e.getMessage());
        }
    }

    private ToolResult compactMemory(Path memDir, boolean apply, String scope, String sessionId) throws IOException {
        MemoryCompactor.Plan plan = apply ? MemoryCompactor.apply(memDir) : MemoryCompactor.plan(memDir);
        if (apply && !plan.isEmpty()) {
            new MemoryChangeLog(memDir).record("compact", scope, INDEX_FILE,
                    "Compacted " + plan.filesRemoved() + " duplicate(s) into " + plan.groups().size() + " group(s)",
                    0, plan.filesRemoved(), null, sessionId);
        }
        String title = "memory: compact " + scope + (apply ? "" : " (dry run)") + " — "
                + plan.filesRemoved() + " duplicate(s) in " + plan.groups().size() + " group(s)";
        return ToolResult.success(title, plan.render(apply),
                Map.of("scope", scope, "applied", apply, "scanned", plan.scanned(),
                        "groups", plan.groups().size(), "removed", plan.filesRemoved()));
    }

    private ToolResult forgetTypedMemory(Path memDir, JsonNode params, String scope, String sessionId)
            throws IOException {
        String explicitFile = params.path("file").asText("").trim();
        String name = params.path("name").asText("").trim();

        String fileName;
        if (!explicitFile.isEmpty()) {
            fileName = sanitizeFileName(explicitFile);
        } else if (!name.isEmpty()) {
            fileName = slug(name) + ".md";
        } else {
            return ToolResult.error("'name' or 'file' is required for forget");
        }

        Path file = memDir.resolve(fileName);
        if (!Files.exists(file)) {
            return ToolResult.error("No memory file at: " + file);
        }
        Files.delete(file);
        ScopedMemoryDelivery.invalidateCache(memDir);

        updateIndex(memDir, fileName, null, null, null, false);
        new MemoryChangeLog(memDir).record("forget", scope, fileName,
                "Removed memory " + fileName, 0, 1, null, sessionId);

        return ToolResult.success("memory: forgot " + scope + "/" + fileName,
                "Removed memory file: " + file,
                Map.of("scope", scope, "file", fileName));
    }

    private ToolResult statsMemory(Path memDir, String scope, int staleDays) {
        if (!Files.isDirectory(memDir)) {
            return ToolResult.success("memory: stats (" + scope + ")",
                    "No memory directory at: " + memDir, Map.of("scope", scope, "active", 0));
        }
        int clampedDays = Math.max(1, staleDays);
        long cutoff = System.currentTimeMillis() - clampedDays * 86_400_000L;
        try (MemorySearchIndex index = new MemorySearchIndex(memDir)) {
            index.open();
            MemorySearchIndex.UsageSummary summary = index.usageSummary(cutoff, 10);
            int indexedCount = indexedFileNames(memDir).size();
            int orphans = Math.max(0, summary.activeCount() - indexedCount);
            StringBuilder sb = new StringBuilder();
            sb.append("Memory stats (").append(scope).append(" — ").append(memDir).append("):\n");
            sb.append("  Active typed:     ").append(summary.activeCount())
                    .append(" (").append(summary.scopedCount()).append(" with path/command triggers)\n");
            sb.append("  Superseded:       ").append(summary.supersededCount()).append("\n");
            sb.append("  Archived:         ").append(summary.archivedCount()).append("\n");
            sb.append("  MEMORY.md links:  ").append(indexedCount)
                    .append(orphans > 0 ? " (~" + orphans + " active file(s) not indexed; run sync_index)" : "")
                    .append("\n");
            sb.append("  Stale unused (>=").append(clampedDays).append("d project, 0 recalls): ")
                    .append(summary.staleUnused().size()).append("\n");
            if (!summary.topUsed().isEmpty()) {
                sb.append("\nMost used memories:\n");
                for (MemorySearchIndex.UsageEntry e : summary.topUsed()) {
                    sb.append("  - ").append(e.fileName()).append(" [").append(e.type()).append("]")
                            .append(" recalled=").append(e.timesRecalled())
                            .append(", surfaced=").append(e.timesSurfaced()).append("\n");
                }
            }
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("scope", scope);
            meta.put("active", summary.activeCount());
            meta.put("superseded", summary.supersededCount());
            meta.put("archived", summary.archivedCount());
            meta.put("scoped", summary.scopedCount());
            meta.put("indexed", indexedCount);
            meta.put("staleUnused", summary.staleUnused().size());
            return ToolResult.success("memory: stats " + scope + " (" + summary.activeCount() + " active)",
                    sb.toString(), meta);
        } catch (SQLException | IOException e) {
            return ToolResult.error("Failed to compute memory stats: " + e.getMessage());
        }
    }

    private ToolResult pruneMemory(Path memDir, String scope, int staleDays, boolean apply,
                                   String sessionId) throws IOException {
        if (!Files.isDirectory(memDir)) {
            return ToolResult.success("memory: prune (" + scope + ")",
                    "No memory directory at: " + memDir, Map.of("scope", scope, "candidates", 0));
        }
        int clampedDays = Math.max(1, staleDays);
        long cutoff = System.currentTimeMillis() - clampedDays * 86_400_000L;
        List<MemorySearchIndex.UsageEntry> candidates;
        try (MemorySearchIndex index = new MemorySearchIndex(memDir)) {
            index.open();
            candidates = index.usageSummary(cutoff, 1).staleUnused();
        } catch (SQLException e) {
            throw new IOException("Unable to inspect memory index for prune", e);
        }

        if (candidates.isEmpty()) {
            return ToolResult.success("memory: prune " + scope + " — 0 stale unused project memories",
                    "No active project memories older than " + clampedDays + " days with 0 recalls.",
                    Map.of("scope", scope, "applied", apply, "candidates", 0, "archived", 0));
        }

        int archived = 0;
        if (apply) {
            for (MemorySearchIndex.UsageEntry entry : candidates) {
                Path file = memDir.resolve(entry.fileName());
                if (!Files.isRegularFile(file)) continue;
                String raw = Files.readString(file, StandardCharsets.UTF_8);
                writeAtomically(file, setFrontmatterStatus(raw, "archived"));
                updateIndex(memDir, entry.fileName(), null, null, null, false);
                archived++;
            }
            if (archived > 0) {
                new MemoryChangeLog(memDir).record("prune", scope, INDEX_FILE,
                        "Archived " + archived + " stale unused project memories (>=" + clampedDays + "d)",
                        0, archived, null, sessionId);
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append(apply ? "Archived " : "Would archive ").append(candidates.size())
                .append(" stale unused project memor").append(candidates.size() == 1 ? "y" : "ies")
                .append(" (>=").append(clampedDays).append(" days old, 0 recalls; feedback/user/reference untouched):\n");
        int shown = 0;
        for (MemorySearchIndex.UsageEntry entry : candidates) {
            if (shown++ >= 30) {
                sb.append("  ... and ").append(candidates.size() - 30).append(" more\n");
                break;
            }
            sb.append("  - ").append(entry.fileName()).append(" (").append(entry.name()).append(")\n");
        }
        if (!apply) {
            sb.append("Dry run: nothing changed. Re-run with apply=true to mark status=archived and remove from MEMORY.md.");
        } else {
            sb.append("Files remain on disk with status: archived and are excluded from active recall/MEMORY.md.");
        }
        return ToolResult.success("memory: prune " + scope + (apply ? "" : " (dry run)") + " — " + candidates.size(),
                sb.toString(),
                Map.of("scope", scope, "applied", apply, "candidates", candidates.size(), "archived", archived));
    }

    private ToolResult syncIndexMemory(Path memDir, String scope, String sessionId) throws IOException {
        if (!Files.isDirectory(memDir)) {
            return ToolResult.success("memory: sync_index (" + scope + ")",
                    "No memory directory at: " + memDir, Map.of("scope", scope, "added", 0, "removed", 0));
        }
        Path indexFile = memDir.resolve(INDEX_FILE);
        List<String> lines = Files.exists(indexFile)
                ? new ArrayList<>(Files.readAllLines(indexFile, StandardCharsets.UTF_8))
                : new ArrayList<>(List.of("# Kompile Memory Index", ""));

        Map<String, Frontmatter> activeByFile = new LinkedHashMap<>();
        List<Path> diskFiles;
        try (Stream<Path> stream = Files.list(memDir)) {
            diskFiles = stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".md"))
                    .filter(p -> !p.getFileName().toString().equals(INDEX_FILE))
                    .sorted(Comparator.comparingLong(p -> {
                        try { return Files.getLastModifiedTime(p).toMillis(); } catch (IOException e) { return 0L; }
                    }))
                    .toList();
        }
        for (Path f : diskFiles) {
            Frontmatter fm = parseFrontmatter(Files.readString(f, StandardCharsets.UTF_8));
            if (fm != null && MEMORY_TYPES.contains(fm.type) && !MemorySearchIndex.INACTIVE_STATUSES.contains(fm.status)) {
                activeByFile.put(f.getFileName().toString(), fm);
            }
        }

        Pattern linkPattern = Pattern.compile("\\]\\(([^)\\s]+\\.md)\\)");
        Set<String> kept = new LinkedHashSet<>();
        List<String> cleaned = new ArrayList<>();
        int removed = 0;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("- [")) {
                var matcher = linkPattern.matcher(trimmed);
                if (matcher.find()) {
                    String ref = matcher.group(1);
                    if (!activeByFile.containsKey(ref) || !kept.add(ref)) {
                        removed++;
                        continue;
                    }
                }
            }
            cleaned.add(line);
        }

        int added = 0;
        for (Map.Entry<String, Frontmatter> entry : activeByFile.entrySet()) {
            String fileName = entry.getKey();
            if (kept.contains(fileName)) continue;
            Frontmatter fm = entry.getValue();
            String displayName = fm.name.isEmpty() ? fileName.replaceFirst("\\.md$", "") : fm.name;
            String hook = fm.description.isEmpty() ? displayName : fm.description;
            if (hook.length() > 120) hook = hook.substring(0, 117) + "...";
            cleaned.add("- [" + escapeMarkdown(displayName) + "](" + fileName + ") — ["
                    + fm.type + "] " + hook);
            added++;
        }

        if (added > 0 || removed > 0) {
            writeAtomically(indexFile, String.join("\n", cleaned) + "\n");
            new MemoryChangeLog(memDir).record("sync_index", scope, INDEX_FILE,
                    "Synced MEMORY.md: +" + added + " / -" + removed + " (" + activeByFile.size() + " active)",
                    added, removed, null, sessionId);
        }
        return ToolResult.success("memory: sync_index " + scope + " (+" + added + "/-" + removed + ")",
                "Synced " + indexFile + ": added " + added + " missing active entr"
                        + (added == 1 ? "y" : "ies") + ", removed " + removed
                        + " dangling/inactive entr" + (removed == 1 ? "y" : "ies")
                        + " (" + activeByFile.size() + " active typed memories).",
                Map.of("scope", scope, "added", added, "removed", removed, "active", activeByFile.size()));
    }

    /**
     * Reconciles {@code MEMORY.md} inside {@code memDir} from all active typed memory files on disk
     * in deterministic filename order, preserving non-link prose lines. Safe to call after peer sync,
     * source pull, or remote memory writes/deletes so {@code ChatMemory} immediately sees synced memories.
     */
    public static void reconcileIndexBestEffort(Path memDir) {
        if (memDir == null || !Files.isDirectory(memDir)) {
            return;
        }
        try {
            Path indexFile = memDir.resolve(INDEX_FILE);
            List<String> existingLines = Files.exists(indexFile)
                    ? Files.readAllLines(indexFile, StandardCharsets.UTF_8)
                    : List.of();

            Map<String, Frontmatter> activeByFile = new TreeMap<>();
            try (Stream<Path> stream = Files.list(memDir)) {
                List<Path> diskFiles = stream.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".md"))
                        .filter(p -> !p.getFileName().toString().equals(INDEX_FILE))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .toList();
                for (Path f : diskFiles) {
                    Frontmatter fm = parseFrontmatter(Files.readString(f, StandardCharsets.UTF_8));
                    if (fm != null && MEMORY_TYPES.contains(fm.type)
                            && !MemorySearchIndex.INACTIVE_STATUSES.contains(fm.status)) {
                        activeByFile.put(f.getFileName().toString(), fm);
                    }
                }
            }
            if (activeByFile.isEmpty() && !Files.exists(indexFile)) {
                return;
            }

            Pattern linkPattern = Pattern.compile("\\]\\(([^)\\s]+\\.md)\\)");
            List<String> proseLines = new ArrayList<>();
            for (String line : existingLines) {
                String trimmed = line.trim();
                if (trimmed.startsWith("- [") && linkPattern.matcher(trimmed).find()) {
                    continue;
                }
                proseLines.add(line);
            }
            if (proseLines.isEmpty()) {
                proseLines.add("# Kompile Memory Index");
                proseLines.add("");
            }
            List<String> rebuilt = new ArrayList<>(proseLines);
            for (Map.Entry<String, Frontmatter> entry : activeByFile.entrySet()) {
                String fileName = entry.getKey();
                Frontmatter fm = entry.getValue();
                String displayName = fm.name.isEmpty() ? fileName.replaceFirst("\\.md$", "") : fm.name;
                String hook = fm.description.isEmpty() ? displayName : fm.description;
                if (hook.length() > 120) hook = hook.substring(0, 117) + "...";
                rebuilt.add("- [" + escapeMarkdown(displayName) + "](" + fileName + ") — ["
                        + fm.type + "] " + hook);
            }
            String nextContent = String.join("\n", rebuilt) + "\n";
            if (!Files.exists(indexFile) || !nextContent.equals(Files.readString(indexFile, StandardCharsets.UTF_8))) {
                writeAtomically(indexFile, nextContent);
            }
        } catch (IOException ignored) {
            // Best-effort index reconciliation.
        }
    }

    /** Returns true when {@code file} contains only the standard header and generated memory index links. */
    public static boolean isDerivedMemoryIndexOnly(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return true;
        }
        try {
            Pattern linkPattern = Pattern.compile("\\]\\(([^)\\s]+\\.md)\\)");
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.equals("# Kompile Memory Index") || trimmed.equals("# Memory")) {
                    continue;
                }
                if (trimmed.startsWith("- [") && linkPattern.matcher(trimmed).find()) {
                    continue;
                }
                return false;
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private ToolResult changelogMemory(Path memDir, String scope, JsonNode params) {
        int limit = Math.max(1, Math.min(100, params.path("top_k").asInt(20)));
        String actionFilter = params.path("query").asText("").trim();
        List<MemoryChangeLog.ChangeLogEntry> entries = new MemoryChangeLog(memDir)
                .query(null, actionFilter.isEmpty() ? null : actionFilter, null, limit);
        return ToolResult.success("memory: changelog " + scope + " (" + entries.size() + ")",
                MemoryChangeLog.formatEntries(entries),
                Map.of("scope", scope, "entries", entries.size()));
    }

    private static Set<String> indexedFileNames(Path memDir) {
        Path indexFile = memDir.resolve(INDEX_FILE);
        if (!Files.isRegularFile(indexFile)) return Set.of();
        Set<String> names = new LinkedHashSet<>();
        Pattern linkPattern = Pattern.compile("\\]\\(([^)\\s]+\\.md)\\)");
        try {
            for (String line : Files.readAllLines(indexFile, StandardCharsets.UTF_8)) {
                if (!line.trim().startsWith("- [")) continue;
                var m = linkPattern.matcher(line);
                if (m.find()) names.add(m.group(1));
            }
        } catch (IOException ignored) { }
        return names;
    }

    static void recordUsageBestEffort(Path memDir, Collection<String> fileNames, boolean surfacedOnly) {
        if (memDir == null || fileNames == null || fileNames.isEmpty() || !Files.isDirectory(memDir)) return;
        try (MemorySearchIndex index = new MemorySearchIndex(memDir)) {
            index.openWithoutSync();
            if (surfacedOnly) index.recordSurfaced(fileNames);
            else index.recordRecalled(fileNames);
        } catch (SQLException | IOException ignored) { }
    }

    /**
     * Ranked typed recall. With no explicit {@code scope}, project and global memory are
     * searched together, like {@code search}, so the mandated per-turn recall reaches memories
     * saved at user level; each match is tagged with the scope it came from and a file present
     * in both is reported once (project wins). Relevance first, then newest first.
     */
    ToolResult recallTypedMemory(Path memDir, JsonNode params, String scope)
            throws IOException {
        return recallTypedMemory(memDir, params, scope, null);
    }

    ToolResult recallTypedMemory(Path memDir, JsonNode params, String scope, Path workDir)
            throws IOException {
        String query = params.path("query").asText("").trim();
        String typeFilter = params.path("memoryType").asText("").trim().toLowerCase();
        if (query.isEmpty() && typeFilter.isEmpty()) {
            return ToolResult.error("'query' or 'memoryType' is required for recall");
        }

        int maxResults = boundedTopK(params.path("top_k").asInt(DEFAULT_RECALL_RESULTS),
                DEFAULT_RECALL_RESULTS);
        int bodyLimit = params.path("full").asBoolean(false) ? FULL_RECALL_BODY_CHARS : MAX_RECALL_BODY_CHARS;
        boolean mergeScopes = workDir != null && !params.hasNonNull("scope");
        String reportedScope = mergeScopes ? "project+global" : scope;

        List<Map<String, Object>> matches = rankedRecall(memDir, workDir, scope, mergeScopes,
                query, typeFilter, maxResults);
        boolean associativeExpand = params.path("associative_expand").asBoolean(false);
        List<Map<String, Object>> expandedMatches = (associativeExpand && !matches.isEmpty())
                ? MemorySearchIndex.expandAssociative(memDir, matches, typeFilter, Math.min(maxResults, 5))
                : List.of();
        for (Map<String, Object> exp : expandedMatches) {
            exp.putIfAbsent("scope", scope);
        }
        String temporalSupplement = "";
        if (!query.isEmpty() && ChronologicalMemoryTimeline.hasTemporalCue(query)) {
            int temporalCap = Math.min(bodyLimit * 2, 16_000);
            temporalSupplement = ChronologicalMemoryTimeline.selectTemporalShards(memDir, query, temporalCap);
        }
        if (matches.isEmpty() && temporalSupplement.isBlank()) {
            return ToolResult.success("No memory matches for query='" + query
                    + "' type='" + typeFilter + "'");
        }
        if (!matches.isEmpty()) {
            recordMatchesUsage(matches, memDir, workDir, scope, false);
        }
        StringBuilder rendered = new StringBuilder();
        if (!matches.isEmpty()) {
            rendered.append(renderRecall(matches, bodyLimit));
        }
        if (!expandedMatches.isEmpty()) {
            if (rendered.length() > 0) rendered.append("\n");
            rendered.append("## Associative & Local-Context Expansion (SparseMem)\n\n");
            for (Map<String, Object> exp : expandedMatches) {
                rendered.append("### ").append(exp.get("name"))
                        .append(" (").append(exp.get("type")).append(", ")
                        .append(exp.get("scope")).append('/').append(exp.get("file")).append(")")
                        .append(" [via ").append(exp.get("expansionSource"))
                        .append(" from ").append(exp.get("linkedFrom"));
                @SuppressWarnings("unchecked")
                List<String> units = (List<String>) exp.getOrDefault("sharedUnits", List.of());
                if (!units.isEmpty()) {
                    rendered.append("; shared units=").append(units);
                }
                rendered.append("]\n");
                String desc = String.valueOf(exp.getOrDefault("description", ""));
                if (!desc.isEmpty()) rendered.append(desc).append("\n\n");
                String body = String.valueOf(exp.getOrDefault("body", ""));
                if (body.length() > bodyLimit) {
                    body = body.substring(0, bodyLimit) + "\n...[truncated; use memory action=read file="
                            + exp.get("file") + " scope=" + exp.get("scope") + " for full content]";
                }
                rendered.append(body).append("\n\n");
            }
        }
        if (!temporalSupplement.isBlank()) {
            if (rendered.length() > 0) rendered.append("\n");
            rendered.append("## Chronological Timeline / Temporal Window\n\n")
                    .append(temporalSupplement).append("\n");
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("scope", reportedScope);
        meta.put("matches", matches.size());
        meta.put("top_k", maxResults);
        if (associativeExpand) {
            meta.put("associativeExpandedCount", expandedMatches.size());
            meta.put("associativeExpandedFiles", expandedMatches.stream()
                    .map(m -> String.valueOf(m.get("file"))).toList());
        }
        if (!temporalSupplement.isBlank()) {
            meta.put("temporalBoost", true);
        }
        return ToolResult.success("memory: recall " + matches.size() + " matches",
                rendered.toString().trim(), meta);
    }

    private ToolResult timelineMemory(Path memDir, String scope, JsonNode params, String sessionId)
            throws IOException {
        String content = params.path("content").asText("").trim();
        if (!content.isEmpty()) {
            String dateLabel = params.path("description").asText("").trim();
            String speaker = params.path("name").asText("user").trim();
            Path timeline = ChronologicalMemoryTimeline.appendTurn(
                    memDir, sessionId, dateLabel, speaker, content);
            reconcileIndexBestEffort(memDir);
            return ToolResult.success("memory: timeline updated",
                    "Appended chronological turn to " + timeline.getFileName() + " (scope=" + scope + ").",
                    Map.of("scope", scope, "file", timeline.getFileName().toString()));
        }
        String query = params.path("query").asText("").trim();
        int cap = params.path("full").asBoolean(false)
                ? ChronologicalMemoryTimeline.DEFAULT_TIMELINE_MAX_CHARS : 12_000;
        String text = !query.isEmpty()
                ? ChronologicalMemoryTimeline.selectTemporalShards(memDir, query, cap)
                : readTimelineOverview(memDir, cap);
        if (text.isBlank()) {
            return ToolResult.success("memory: timeline empty",
                    "No chronological timeline recorded yet in scope=" + scope
                            + ". Pass content='...' to record a dated turn.",
                    Map.of("scope", scope, "empty", true));
        }
        return ToolResult.success("memory: timeline", text, Map.of("scope", scope));
    }

    private static String readTimelineOverview(Path memDir, int maxChars) throws IOException {
        Path timeline = memDir.resolve(ChronologicalMemoryTimeline.TIMELINE_FILE_NAME);
        if (!Files.isRegularFile(timeline)) return "";
        String body = ChronologicalMemoryTimeline.stripFrontmatter(Files.readString(timeline, StandardCharsets.UTF_8));
        return body.length() <= maxChars ? body : body.substring(0, maxChars).trim();
    }

    private ToolResult observeMemory(Path memDir, String scope, JsonNode params) throws IOException {
        MemoryObserverService.LlmCompleter completer = this.observerCompleter;
        if (completer == null) {
            List<Path> obsShards = Files.isDirectory(memDir)
                    ? ChronologicalMemoryTimeline.listShards(memDir, "o\\d{4}_obs\\.md") : List.of();
            boolean hasMaster = Files.isRegularFile(
                    memDir.resolve(ChronologicalMemoryTimeline.OBSERVATIONS_MASTER_FILE));
            return ToolResult.success("memory: observe status",
                    "Observer consolidation is opt-in ($0 by default). Existing observation shards: "
                            + obsShards.size() + ", observations_master.md=" + hasMaster
                            + ". Configure an observer LLM completer to distill session shards.",
                    Map.of("scope", scope, "observationShards", obsShards.size(), "hasMaster", hasMaster));
        }
        MemoryObserverService.ConsolidationResult res =
                MemoryObserverService.consolidateDirectory(memDir, completer);
        reconcileIndexBestEffort(memDir);
        return ToolResult.success("memory: observe consolidated",
                "Observed " + res.sessionsObserved() + " session shards into "
                        + res.windowsWritten() + " observation window(s) (reflected=" + res.reflected()
                        + ", masterChars=" + res.masterChars() + ").",
                Map.of("scope", scope, "sessionsObserved", res.sessionsObserved(),
                        "windowsWritten", res.windowsWritten(), "reflected", res.reflected()));
    }

    private static void recordMatchesUsage(List<Map<String, Object>> matches, Path memDir, Path workDir,
                                           String defaultScope, boolean surfacedOnly) {
        List<String> primaryFiles = new ArrayList<>();
        List<String> globalFiles = new ArrayList<>();
        Path globalDir = workDir == null ? null : memoryDirectory("global", workDir);
        for (Map<String, Object> m : matches) {
            String f = String.valueOf(m.getOrDefault("file", ""));
            if (f.isEmpty()) continue;
            String matchScope = String.valueOf(m.getOrDefault("scope", defaultScope));
            if ("global".equals(matchScope) && globalDir != null && !globalDir.equals(memDir)) {
                globalFiles.add(f);
            } else {
                primaryFiles.add(f);
            }
        }
        recordUsageBestEffort(memDir, primaryFiles, surfacedOnly);
        if (!globalFiles.isEmpty()) {
            recordUsageBestEffort(globalDir, globalFiles, surfacedOnly);
        }
    }

    private static List<Map<String, Object>> rankedRecall(Path memDir, Path workDir, String scope,
            boolean mergeScopes, String query, String typeFilter, int maxResults) throws IOException {
        Map<String, Map<String, Object>> unique = new LinkedHashMap<>();
        List<Path> dirs = new ArrayList<>();
        dirs.add(memDir);
        if (mergeScopes) {
            Path global = memoryDirectory("global", workDir);
            if (!global.equals(memDir)) dirs.add(global);
        }
        for (Path dir : dirs) {
            if (!Files.exists(dir)) continue;
            String dirScope = dir.equals(memDir) ? scope : "global";
            for (Map<String, Object> match : rankedTypedMatches(dir, query, typeFilter, maxResults)) {
                match.put("scope", dirScope);
                // Same file name in both scopes: keep the project copy.
                unique.putIfAbsent(String.valueOf(match.get("file")), match);
            }
        }
        List<Map<String, Object>> matches = new ArrayList<>(unique.values());
        matches.sort(RECALL_ORDER);
        return matches.subList(0, Math.min(matches.size(), maxResults));
    }

    private static String renderRecall(List<Map<String, Object>> matches, int bodyLimit) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> m : matches) {
            sb.append("## ").append(m.get("name"))
                    .append(" (").append(m.get("type")).append(", ")
                    .append(m.get("scope")).append('/').append(m.get("file")).append(")\n");
            String description = String.valueOf(m.getOrDefault("description", ""));
            if (!description.isEmpty()) {
                sb.append(description).append("\n\n");
            }
            String body = String.valueOf(m.getOrDefault("body", ""));
            if (body.length() > bodyLimit) {
                body = body.substring(0, bodyLimit) + "\n...[truncated; use memory action=read file="
                        + m.get("file") + " scope=" + m.get("scope") + " for full content]";
            }
            sb.append(body).append("\n\n");
        }
        return sb.toString();
    }

    public enum TaskMemoryStatus { MATCHES, NO_MATCHES, FAILED, UNAVAILABLE }

    public record TaskMemoryResult(TaskMemoryStatus status, String context) {
        public boolean successful() {
            return status == TaskMemoryStatus.MATCHES || status == TaskMemoryStatus.NO_MATCHES;
        }
    }

    /** Bounded typed memories for the actual request; evidence, not workflow rules. */
    public static TaskMemoryResult retrieveTaskMemory(Path workDir, String request) {
        if (workDir == null || request == null) {
            return new TaskMemoryResult(TaskMemoryStatus.UNAVAILABLE, "");
        }
        List<String> tokens = extractTaskQueryTokens(request);
        if (tokens.isEmpty()) return noTaskMemoryMatches();
        String query = String.join(" ", tokens);
        try {
            Path projectDir = memoryDirectory("project", workDir);
            List<Map<String, Object>> candidates = rankedRecall(projectDir,
                    workDir, "project", true, query, "", TASK_MEMORY_MAX_RESULTS * 3);
            List<Map<String, Object>> matches = candidates.stream()
                    .filter(m -> passesTaskRelevanceFloor(m, tokens))
                    .limit(TASK_MEMORY_MAX_RESULTS)
                    .toList();
            if (matches.isEmpty()) return noTaskMemoryMatches();
            recordMatchesUsage(matches, projectDir, workDir, "project", true);
            String quoted = renderRecall(matches, TASK_MEMORY_BODY_CHARS).replace("<", "&lt;").indent(2);
            String prefix = TASK_MEMORY_HEADER + "Historical context; verify before relying on it.\n";
            int room = TASK_MEMORY_CONTEXT_CHARS - prefix.length();
            return new TaskMemoryResult(TaskMemoryStatus.MATCHES, quoted.length() <= room ? prefix + quoted
                    : prefix + quoted.substring(0, room - 20) + "\n  ... (truncated)\n");
        } catch (IOException e) {
            return new TaskMemoryResult(TaskMemoryStatus.FAILED,
                    TASK_MEMORY_HEADER + "Host recall failed; use the memory tool to retry.\n");
        }
    }

    /**
     * Extract high-signal query tokens from a user request: drop conversational stop words,
     * prioritize code/path identifiers (camelCase, snake_case, kebab-case, digits, paths),
     * then longest distinct domain tokens.
     */
    static List<String> extractTaskQueryTokens(String request) {
        if (request == null || request.isBlank()) return List.of();
        String sample = request.substring(0, Math.min(request.length(), 4_096));
        Map<String, Integer> scored = new LinkedHashMap<>();
        for (String raw : sample.split("[^\\p{L}\\p{N}_./-]+")) {
            if (raw.isEmpty()) continue;
            boolean looksTechnical = raw.indexOf('_') >= 0 || raw.indexOf('.') >= 0
                    || raw.indexOf('/') >= 0 || raw.indexOf('-') >= 0
                    || hasCamelCase(raw) || hasDigit(raw);
            for (String piece : raw.split("[./-]+")) {
                String token = piece.toLowerCase(Locale.ROOT);
                if (token.length() < 3 || token.length() > 80) continue;
                if (TASK_QUERY_STOP_WORDS.contains(token)) continue;
                int priority = (looksTechnical ? 100 : 0) + token.length();
                scored.merge(token, priority, Math::max);
            }
        }
        return scored.entrySet().stream()
                .sorted(Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue).reversed()
                        .thenComparing(Map.Entry::getKey))
                .limit(10)
                .map(Map.Entry::getKey)
                .toList();
    }

    private static boolean hasCamelCase(String s) {
        boolean lower = false, upper = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLowerCase(c)) lower = true;
            else if (Character.isUpperCase(c) && i > 0) upper = true;
            if (lower && upper) return true;
        }
        return false;
    }

    private static boolean hasDigit(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isDigit(s.charAt(i))) return true;
        }
        return false;
    }

    /**
     * Guard against single-common-word FTS5 OR noise on multi-word prompts:
     * requires either a title/description hit or at least two distinct query tokens matched.
     */
    static boolean passesTaskRelevanceFloor(Map<String, Object> match, List<String> tokens) {
        if (tokens == null || tokens.size() <= 1) return true;
        String header = (String.valueOf(match.getOrDefault("name", "")) + " "
                + String.valueOf(match.getOrDefault("description", ""))).toLowerCase(Locale.ROOT);
        String body = String.valueOf(match.getOrDefault("body", "")).toLowerCase(Locale.ROOT);
        int distinctHits = 0;
        for (String token : tokens) {
            if (header.contains(token)) return true;
            if (body.contains(token)) {
                distinctHits++;
                if (distinctHits >= 2) return true;
            }
        }
        return false;
    }

    private static TaskMemoryResult noTaskMemoryMatches() {
        return new TaskMemoryResult(TaskMemoryStatus.NO_MATCHES,
                TASK_MEMORY_HEADER + "No task-relevant typed memories matched this request.\n");
    }

    public static String taskMemoryContext(Path workDir, String request) {
        TaskMemoryResult result = retrieveTaskMemory(workDir, request);
        return result.status() == TaskMemoryStatus.NO_MATCHES ? "" : result.context();
    }

    public static String withTaskMemory(Path workDir, String request) {
        if (request == null || !subagentMemoryEnabled()) return request;
        return prependMemoryContext(request, taskMemoryContext(workDir, ReminderManager.stripReminderBlock(request)));
    }

    /** Preserve the leading reminder block and the original request. */
    public static String prependMemoryContext(String request, String context) {
        if (context.isEmpty()) return request;
        String bare = ReminderManager.stripReminderBlock(request);
        String reminders = request.substring(0, request.length() - bare.length());
        return reminders + "<memory_context>\n" + context + "</memory_context>\n\n" + bare;
    }

    public static boolean subagentMemoryEnabled() {
        return Boolean.parseBoolean(System.getProperty("kompile.subagent.memory", "true"));
    }

    /**
     * Effective relevance (BM25 blended with smooth 60-day recency decay, standing-rule
     * type boost, and explicit recall usage), then newest file first, then file name.
     * Scores from {@link MemorySearchIndex} are negative (smaller = better).
     */
    static final Comparator<Map<String, Object>> RECALL_ORDER = Comparator
            .comparingDouble(MemoryTool::effectiveRecallScore)
            .thenComparing(m -> -lastModified(m))
            .thenComparing(m -> String.valueOf(m.get("file")));

    static double effectiveRecallScore(Map<String, Object> m) {
        double raw = ((Number) m.getOrDefault("score", 0.0)).doubleValue();
        if (raw == 0.0) return 0.0;
        long modified = lastModified(m);
        double ageDays = modified <= 0L ? 0.0
                : Math.max(0.0, (System.currentTimeMillis() - modified) / 86_400_000.0);
        double recencyWeight = 1.0 / (1.0 + ageDays / RECENCY_HALF_LIFE_DAYS);
        String type = String.valueOf(m.getOrDefault("type", ""));
        double typeWeight = ("feedback".equals(type) || "user".equals(type)) ? 1.15 : 1.0;
        int recalled = ((Number) m.getOrDefault("times_recalled", 0)).intValue();
        double usageBoost = 1.0 + Math.min(0.20, 0.04 * Math.log1p(Math.max(0, recalled)));
        return raw * recencyWeight * typeWeight * usageBoost;
    }

    static long lastModified(Map<String, Object> m) {
        Object modified = m.get("last_modified");
        return modified instanceof Number n ? n.longValue() : 0L;
    }

    private static List<Map<String, Object>> rankedTypedMatches(Path memDir, String query,
                                                           String typeFilter, int maxResults)
            throws IOException {
        try (MemorySearchIndex index = new MemorySearchIndex(memDir)) {
            index.open();
            List<Map<String, Object>> results = new ArrayList<>();
            if (typeFilter.isEmpty()) {
                // Recall is the typed-memory API: exclude raw markdown files
                // unless they carry one of the supported typed frontmatter types.
                int candidateLimit = Math.max(maxResults, maxResults * MEMORY_TYPES.size());
                results.addAll(index.searchTypes(query, MEMORY_TYPES, candidateLimit));
            } else {
                results.addAll(index.search(query, typeFilter, maxResults));
            }
            results.sort(RECALL_ORDER);
            return results.subList(0, Math.min(maxResults, results.size()));
        } catch (SQLException e) {
            throw new IOException("Unable to search typed memory index", e);
        }
    }

    private static int boundedTopK(int requested, int fallback) {
        if (requested <= 0) return fallback;
        return Math.min(requested, MAX_RECALL_RESULTS);
    }

    private ToolResult listByType(Path memDir, JsonNode params, String scope) throws IOException {
        String typeFilter = params.path("memoryType").asText("").trim().toLowerCase();

        if (!Files.exists(memDir)) {
            return ToolResult.success("No memory directory at: " + memDir);
        }

        Map<String, List<String>> byType = new TreeMap<>();
        for (String t : MEMORY_TYPES) byType.put(t, new ArrayList<>());

        try (var files = Files.list(memDir)) {
            for (Path f : files.filter(p -> !Files.isDirectory(p)).toList()) {
                String fn = f.getFileName().toString();
                if (!fn.endsWith(".md") || fn.equals(INDEX_FILE)) continue;
                String content;
                try {
                    content = Files.readString(f, StandardCharsets.UTF_8);
                } catch (IOException e) {
                    continue;
                }
                Frontmatter fm = parseFrontmatter(content);
                if (fm == null) continue;
                List<String> bucket = byType.get(fm.type);
                if (bucket == null) continue;
                String desc = fm.description.isEmpty() ? "" : " — " + fm.description;
                bucket.add(fn + ": " + fm.name + desc);
            }
        }

        StringBuilder sb = new StringBuilder();
        int total = 0;
        for (Map.Entry<String, List<String>> e : byType.entrySet()) {
            if (!typeFilter.isEmpty() && !typeFilter.equals(e.getKey())) continue;
            sb.append("\n[").append(e.getKey()).append("] (")
                    .append(e.getValue().size()).append(")\n");
            if (e.getValue().isEmpty()) {
                sb.append("  (none)\n");
            } else {
                for (String line : e.getValue()) {
                    sb.append("  ").append(line).append("\n");
                    total++;
                }
            }
        }
        return ToolResult.success("memory: types (" + total + ")", sb.toString(),
                Map.of("scope", scope, "total", total));
    }

    /**
     * Maintain MEMORY.md as an index of typed memory files. Each typed memory
     * has a line like: {@code - [name](file.md) — [type] description}.
     */
    private void updateIndex(Path memDir, String fileName, String name,
                             String description, String type, boolean add) throws IOException {
        Path indexFile = memDir.resolve(INDEX_FILE);
        List<String> lines;
        if (Files.exists(indexFile)) {
            lines = new ArrayList<>(Files.readAllLines(indexFile, StandardCharsets.UTF_8));
        } else {
            lines = new ArrayList<>();
        }

        // Remove any existing pointer at this file
        String pointer = "](" + fileName + ")";
        lines.removeIf(l -> l.trim().startsWith("- [") && l.contains(pointer));

        if (add) {
            if (lines.isEmpty()) {
                lines.add("# Kompile Memory Index");
                lines.add("");
            }
            String hook = description == null || description.isEmpty() ? name : description;
            if (hook.length() > 120) hook = hook.substring(0, 117) + "...";
            String entry = "- [" + escapeMarkdown(name) + "](" + fileName + ") — ["
                    + type + "] " + hook;
            lines.add(entry);
        }

        Files.createDirectories(memDir);
        writeAtomically(indexFile, String.join("\n", lines) + "\n");
    }

    // ========================================================================
    // Knowledge graph operations (MCP memory server API)
    // ========================================================================

    private static class Entity {
        String name;
        String entityType;
        List<String> observations = new ArrayList<>();
    }

    private static class Relation {
        String from;
        String to;
        String relationType;
    }

    private static class Graph {
        Map<String, Entity> entities = new LinkedHashMap<>();
        List<Relation> relations = new ArrayList<>();
    }

    private Graph loadGraph(Path memDir) throws IOException {
        Graph g = new Graph();
        Path gf = memDir.resolve(GRAPH_FILE);
        if (!Files.exists(gf)) return g;

        List<String> lines = Files.readAllLines(gf, StandardCharsets.UTF_8);
        for (String line : lines) {
            if (line.isBlank()) continue;
            try {
                JsonNode node = MAPPER.readTree(line);
                String type = node.path("type").asText("");
                if ("entity".equals(type)) {
                    Entity e = new Entity();
                    e.name = node.path("name").asText("");
                    e.entityType = node.path("entityType").asText("");
                    JsonNode obsNode = node.path("observations");
                    if (obsNode.isArray()) {
                        for (JsonNode o : obsNode) e.observations.add(o.asText(""));
                    }
                    if (!e.name.isEmpty()) g.entities.put(e.name, e);
                } else if ("relation".equals(type)) {
                    Relation r = new Relation();
                    r.from = node.path("from").asText("");
                    r.to = node.path("to").asText("");
                    r.relationType = node.path("relationType").asText("");
                    if (!r.from.isEmpty() && !r.to.isEmpty() && !r.relationType.isEmpty()) {
                        g.relations.add(r);
                    }
                }
            } catch (JsonProcessingException ex) {
                // Skip corrupted lines
            }
        }
        return g;
    }

    private void saveGraph(Path memDir, Graph g) throws IOException {
        Files.createDirectories(memDir);
        StringBuilder sb = new StringBuilder();
        for (Entity e : g.entities.values()) {
            ObjectNode n = MAPPER.createObjectNode();
            n.put("type", "entity");
            n.put("name", e.name);
            n.put("entityType", e.entityType);
            ArrayNode arr = n.putArray("observations");
            for (String o : e.observations) arr.add(o);
            sb.append(MAPPER.writeValueAsString(n)).append("\n");
        }
        for (Relation r : g.relations) {
            ObjectNode n = MAPPER.createObjectNode();
            n.put("type", "relation");
            n.put("from", r.from);
            n.put("to", r.to);
            n.put("relationType", r.relationType);
            sb.append(MAPPER.writeValueAsString(n)).append("\n");
        }
        writeAtomically(memDir.resolve(GRAPH_FILE), sb.toString());
    }

    private ToolResult createEntities(Path memDir, JsonNode params, String scope)
            throws IOException {
        JsonNode entitiesNode = params.path("entities");
        // Allow single entity via top-level name/entityType for convenience
        if ((!entitiesNode.isArray() || entitiesNode.isEmpty())
                && !params.path("name").asText("").isEmpty()) {
            ArrayNode fallback = MAPPER.createArrayNode();
            ObjectNode single = fallback.addObject();
            single.put("name", params.path("name").asText(""));
            single.put("entityType", params.path("description").asText(""));
            entitiesNode = fallback;
        }
        if (!entitiesNode.isArray() || entitiesNode.isEmpty()) {
            return ToolResult.error("'entities' array is required for create_entity");
        }
        Graph g = loadGraph(memDir);
        int added = 0, skipped = 0;
        for (JsonNode en : entitiesNode) {
            String name = en.path("name").asText("").trim();
            if (name.isEmpty()) continue;
            if (g.entities.containsKey(name)) {
                skipped++;
                continue;
            }
            Entity e = new Entity();
            e.name = name;
            e.entityType = en.path("entityType").asText("");
            JsonNode obs = en.path("observations");
            if (obs.isArray()) {
                for (JsonNode o : obs) {
                    String v = o.asText("");
                    if (!v.isEmpty()) e.observations.add(v);
                }
            }
            g.entities.put(name, e);
            added++;
        }
        saveGraph(memDir, g);
        return ToolResult.success(
                "memory: created " + added + " entities"
                        + (skipped > 0 ? " (" + skipped + " already existed)" : ""),
                "Entities: " + added + " added, " + skipped + " skipped (duplicates). "
                        + "Total now: " + g.entities.size(),
                Map.of("scope", scope, "added", added, "skipped", skipped,
                        "total", g.entities.size()));
    }

    private ToolResult createRelations(Path memDir, JsonNode params, String scope)
            throws IOException {
        JsonNode relsNode = params.path("relations");
        if (!relsNode.isArray() || relsNode.isEmpty()) {
            return ToolResult.error("'relations' array is required for create_relation");
        }
        Graph g = loadGraph(memDir);
        int added = 0, skipped = 0;
        for (JsonNode rn : relsNode) {
            String from = rn.path("from").asText("").trim();
            String to = rn.path("to").asText("").trim();
            String relType = rn.path("relationType").asText("").trim();
            if (from.isEmpty() || to.isEmpty() || relType.isEmpty()) continue;
            boolean dup = g.relations.stream().anyMatch(r ->
                    r.from.equals(from) && r.to.equals(to) && r.relationType.equals(relType));
            if (dup) {
                skipped++;
                continue;
            }
            Relation r = new Relation();
            r.from = from;
            r.to = to;
            r.relationType = relType;
            g.relations.add(r);
            added++;
        }
        saveGraph(memDir, g);
        return ToolResult.success(
                "memory: created " + added + " relations"
                        + (skipped > 0 ? " (" + skipped + " duplicates)" : ""),
                "Relations: " + added + " added. Total now: " + g.relations.size(),
                Map.of("scope", scope, "added", added, "skipped", skipped,
                        "total", g.relations.size()));
    }

    private ToolResult addObservations(Path memDir, JsonNode params, String scope)
            throws IOException {
        JsonNode obsNode = params.path("observations");
        if (!obsNode.isArray() || obsNode.isEmpty()) {
            return ToolResult.error("'observations' array is required for add_observation");
        }
        Graph g = loadGraph(memDir);
        int added = 0;
        List<String> missing = new ArrayList<>();
        for (JsonNode on : obsNode) {
            String entityName = on.path("entityName").asText("").trim();
            if (entityName.isEmpty()) continue;
            Entity e = g.entities.get(entityName);
            if (e == null) {
                missing.add(entityName);
                continue;
            }
            JsonNode contents = on.path("contents");
            if (contents.isArray()) {
                for (JsonNode c : contents) {
                    String v = c.asText("");
                    if (!v.isEmpty() && !e.observations.contains(v)) {
                        e.observations.add(v);
                        added++;
                    }
                }
            }
        }
        if (!missing.isEmpty()) {
            return ToolResult.error("Entity not found: " + missing
                    + ". Create the entity first with create_entity.");
        }
        saveGraph(memDir, g);
        return ToolResult.success("memory: added " + added + " observations",
                "Observations added: " + added,
                Map.of("scope", scope, "added", added));
    }

    private ToolResult deleteEntities(Path memDir, JsonNode params, String scope)
            throws IOException {
        Set<String> toDelete = collectNames(params);
        if (toDelete.isEmpty()) {
            return ToolResult.error("'names' array or 'name' is required for delete_entity");
        }
        Graph g = loadGraph(memDir);
        int deleted = 0;
        for (String name : toDelete) {
            if (g.entities.remove(name) != null) deleted++;
        }
        int relsBefore = g.relations.size();
        g.relations.removeIf(r -> toDelete.contains(r.from) || toDelete.contains(r.to));
        int cascaded = relsBefore - g.relations.size();
        saveGraph(memDir, g);
        return ToolResult.success(
                "memory: deleted " + deleted + " entities"
                        + (cascaded > 0 ? " (+ " + cascaded + " cascaded relations)" : ""),
                "Deleted " + deleted + " entities and cascaded " + cascaded + " relations",
                Map.of("scope", scope, "deleted", deleted, "cascadedRelations", cascaded));
    }

    private ToolResult deleteRelations(Path memDir, JsonNode params, String scope)
            throws IOException {
        JsonNode relsNode = params.path("relations");
        if (!relsNode.isArray() || relsNode.isEmpty()) {
            return ToolResult.error("'relations' array is required for delete_relation");
        }
        Graph g = loadGraph(memDir);
        int deleted = 0;
        for (JsonNode rn : relsNode) {
            String from = rn.path("from").asText("");
            String to = rn.path("to").asText("");
            String relType = rn.path("relationType").asText("");
            boolean removed = g.relations.removeIf(r ->
                    r.from.equals(from) && r.to.equals(to) && r.relationType.equals(relType));
            if (removed) deleted++;
        }
        saveGraph(memDir, g);
        return ToolResult.success("memory: deleted " + deleted + " relations",
                "Relations removed: " + deleted,
                Map.of("scope", scope, "deleted", deleted));
    }

    private ToolResult deleteObservations(Path memDir, JsonNode params, String scope)
            throws IOException {
        JsonNode delsNode = params.path("deletions");
        if (!delsNode.isArray() || delsNode.isEmpty()) {
            // Tolerate the same shape under 'observations'
            delsNode = params.path("observations");
        }
        if (!delsNode.isArray() || delsNode.isEmpty()) {
            return ToolResult.error(
                    "'deletions' array is required for delete_observation: "
                            + "[{entityName, observations[]}]");
        }
        Graph g = loadGraph(memDir);
        int removed = 0;
        for (JsonNode dn : delsNode) {
            String entityName = dn.path("entityName").asText("");
            Entity e = g.entities.get(entityName);
            if (e == null) continue;
            JsonNode obsList = dn.path("observations");
            if (obsList.isArray()) {
                for (JsonNode o : obsList) {
                    String v = o.asText("");
                    if (!v.isEmpty() && e.observations.remove(v)) removed++;
                }
            }
        }
        saveGraph(memDir, g);
        return ToolResult.success("memory: deleted " + removed + " observations",
                "Observations removed: " + removed,
                Map.of("scope", scope, "removed", removed));
    }

    private ToolResult readGraph(Path memDir, String scope) throws IOException {
        Graph g = loadGraph(memDir);
        String json = graphToJson(g, g.entities.values(), g.relations);
        return ToolResult.success(
                "memory: graph (" + g.entities.size() + " entities, "
                        + g.relations.size() + " relations)",
                json,
                Map.of("scope", scope,
                        "entities", g.entities.size(),
                        "relations", g.relations.size()));
    }

    private ToolResult searchNodes(Path memDir, String query, String scope) throws IOException {
        if (query.isEmpty()) return ToolResult.error("'query' is required for search_nodes");
        String q = query.toLowerCase();
        Graph g = loadGraph(memDir);
        List<Entity> matches = new ArrayList<>();
        for (Entity e : g.entities.values()) {
            boolean hit = e.name.toLowerCase().contains(q)
                    || e.entityType.toLowerCase().contains(q)
                    || e.observations.stream().anyMatch(o -> o.toLowerCase().contains(q));
            if (hit) matches.add(e);
        }
        Set<String> matchNames = new LinkedHashSet<>();
        for (Entity e : matches) matchNames.add(e.name);
        List<Relation> subRels = g.relations.stream()
                .filter(r -> matchNames.contains(r.from) && matchNames.contains(r.to))
                .toList();
        String json = graphToJson(g, matches, subRels);
        return ToolResult.success(
                "memory: search_nodes '" + query + "' → " + matches.size() + " matches",
                json,
                Map.of("scope", scope, "query", query,
                        "entities", matches.size(),
                        "relations", subRels.size()));
    }

    private ToolResult openNodes(Path memDir, JsonNode params, String scope) throws IOException {
        Set<String> wanted = collectNames(params);
        if (wanted.isEmpty()) {
            return ToolResult.error("'names' array or 'name' is required for open_nodes");
        }
        Graph g = loadGraph(memDir);
        List<Entity> picked = new ArrayList<>();
        for (String n : wanted) {
            Entity e = g.entities.get(n);
            if (e != null) picked.add(e);
        }
        List<Relation> rels = g.relations.stream()
                .filter(r -> wanted.contains(r.from) && wanted.contains(r.to))
                .toList();
        String json = graphToJson(g, picked, rels);
        return ToolResult.success(
                "memory: open_nodes (" + picked.size() + "/" + wanted.size() + ")",
                json,
                Map.of("scope", scope, "requested", wanted.size(), "found", picked.size()));
    }

    private String graphToJson(Graph g, Iterable<Entity> entities,
                               Iterable<Relation> relations) throws JsonProcessingException {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode entArr = root.putArray("entities");
        for (Entity e : entities) {
            ObjectNode en = entArr.addObject();
            en.put("name", e.name);
            en.put("entityType", e.entityType);
            ArrayNode obs = en.putArray("observations");
            for (String o : e.observations) obs.add(o);
        }
        ArrayNode relArr = root.putArray("relations");
        for (Relation r : relations) {
            ObjectNode rn = relArr.addObject();
            rn.put("from", r.from);
            rn.put("to", r.to);
            rn.put("relationType", r.relationType);
        }
        return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root);
    }

    private Set<String> collectNames(JsonNode params) {
        Set<String> wanted = new LinkedHashSet<>();
        JsonNode namesNode = params.path("names");
        if (namesNode.isArray()) {
            for (JsonNode n : namesNode) {
                String v = n.asText("");
                if (!v.isEmpty()) wanted.add(v);
            }
        }
        String singleName = params.path("name").asText("");
        if (!singleName.isEmpty()) wanted.add(singleName);
        return wanted;
    }

    // ========================================================================
    // Static helpers for loading memory content at session start
    // ========================================================================

    /**
     * Loads all MEMORY.md content for injection into the system prompt.
     * Reads both global and project-level MEMORY.md files.
     */
    public static String loadMemoryForContext(Path workDir) {
        StringBuilder sb = new StringBuilder();
        List<Path> indexes = memoryIndexFiles(workDir);
        String globalContent = readFileQuietly(indexes.get(0), Integer.MAX_VALUE);
        String projectContent = readFileQuietly(indexes.get(1), Integer.MAX_VALUE);

        if (globalContent != null) {
            int budget = projectContent == null ? MAX_CONTEXT_INDEX_CHARS : GLOBAL_INDEX_SHARE;
            sb.append("[Global memory - ~/.kompile/memory/MEMORY.md]\n");
            sb.append(selectIndexForContext(globalContent, budget));
            sb.append("\n\n");
        }

        if (projectContent != null) {
            int budget = Math.max(GLOBAL_INDEX_SHARE, MAX_CONTEXT_INDEX_CHARS - sb.length());
            sb.append("[Project memory - .kompile/memory/MEMORY.md]\n");
            sb.append(selectIndexForContext(projectContent, budget));
            sb.append("\n\n");
        }

        return sb.length() > 0 ? sb.toString() : null;
    }

    /**
     * The memory a subagent starts with: the same selected global and project indexes
     * (standing rules, then the newest entries) the parent chat carries every turn.
     * Empty when there is no memory or {@code -Dkompile.subagent.memory=false}.
     */
    public static String subagentMemoryBrief(Path workDir) {
        if (workDir == null || !subagentMemoryEnabled()) {
            return "";
        }
        String memory = loadMemoryForContext(workDir);
        if (memory == null || memory.isBlank()) return "";
        return "# Kompile memory (standing rules and recent memories)\n"
                + "Follow these. Read a memory before relying on it (memory action=recall query=<topic>); "
                + "save durable facts with memory action=save, which merges into an existing "
                + "near-duplicate instead of adding another copy.\n\n"
                + memory.strip() + "\n";
    }

    /** The global and project MEMORY.md paths, in that order, whether or not they exist. */
    public static List<Path> memoryIndexFiles(Path workDir) {
        return List.of(memoryDirectory("global", workDir).resolve(INDEX_FILE),
                memoryDirectory("project", workDir).resolve(INDEX_FILE));
    }

    /** The directory a memory {@code scope} ("global" or project) stores its files in. */
    public static Path memoryDirectory(String scope, Path workDir) {
        if ("global".equalsIgnoreCase(scope)) {
            return KompileHome.homeDirectory().toPath().resolve(MEMORY_DIR);
        }
        return workDir.resolve(".kompile").resolve(MEMORY_DIR);
    }

    /**
     * An index that fits is injected verbatim. A larger one is selected rather than
     * cut from the top: saves append at the bottom, so a head cut showed the oldest
     * entries forever and hid every new memory. Standing rules (entries under a
     * standing/mandate/guidance heading, or typed feedback/user) come first, then the
     * newest entries until the budget is spent.
     *
     * <p>Both groups are emitted newest first (saves append at the bottom, so later
     * index lines are newer). The selection always worked that way; the output used to
     * be iterated in file order, which put the newest entries last, next to the cut.</p>
     */
    static String selectIndexForContext(String content, int budget) {
        String text = content.strip();
        if (text.length() <= budget) return text;
        String[] lines = text.split("\n");
        List<Integer> pinned = new ArrayList<>();
        List<Integer> entries = new ArrayList<>();
        boolean standing = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.startsWith("#")) {
                standing = STANDING_HEADING.matcher(line).find();
            } else if (line.startsWith("- ")) {
                if (standing || line.contains("[feedback]") || line.contains("[user]")) pinned.add(i);
                else entries.add(i);
            }
        }
        int total = pinned.size() + entries.size();
        String notice = "(" + total + " entries, selected: standing rules, then the newest, "
                + "newest first. memory action=recall query=<topic> reaches the rest.)";
        int room = budget - notice.length() - 1;
        if (total == 0 || room <= 0) {
            return text.substring(0, Math.max(0, budget)) + "\n... (index truncated)";
        }
        Set<Integer> chosenPinned = new TreeSet<>();
        Set<Integer> chosenNewest = new TreeSet<>();
        // Rules may take two thirds, so the newest entries always keep some room.
        // Both walks go newest first, so when room runs out it is the oldest that lose it.
        int used = take(lines, pinned, chosenPinned, 0, room * 2 / 3);
        take(lines, entries, chosenNewest, used, room);
        StringBuilder out = new StringBuilder(notice).append('\n');
        appendDescending(out, lines, chosenPinned);
        appendDescending(out, lines, chosenNewest);
        return out.toString().strip();
    }

    /** Selected lines, highest index (newest) first. */
    private static void appendDescending(StringBuilder out, String[] lines, Set<Integer> chosen) {
        for (int i : chosen.stream().sorted(Comparator.reverseOrder()).toList()) {
            out.append(clipEntry(lines[i])).append('\n');
        }
    }

    /**
     * Fits candidates into the remaining room, newest first. An entry too long for what is
     * left is skipped rather than ending the selection: the ones after it are the newest, and
     * they must not lose their place to one oversized line.
     */
    private static int take(String[] lines, List<Integer> candidates,
                            Set<Integer> chosen, int used, int limit) {
        for (int k = candidates.size() - 1; k >= 0; k--) {
            int index = candidates.get(k);
            int cost = clipEntry(lines[index]).length() + 1;
            if (used + cost > limit) continue;
            chosen.add(index);
            used += cost;
        }
        return used;
    }

    private static String clipEntry(String line) {
        String entry = line.strip();
        return entry.length() <= MAX_CONTEXT_ENTRY_CHARS ? entry
                : entry.substring(0, MAX_CONTEXT_ENTRY_CHARS - 3) + "...";
    }

    /**
     * Lists all memory files with their sizes for status display.
     */
    public static String getMemoryStatus(Path workDir) {
        StringBuilder sb = new StringBuilder();

        Path globalDir = KompileHome.homeDirectory().toPath().resolve(MEMORY_DIR);
        Path projectDir = workDir.resolve(".kompile").resolve(MEMORY_DIR);

        int globalCount = countFiles(globalDir);
        int projectCount = countFiles(projectDir);

        sb.append("  Persistent memory: ");
        if (globalCount == 0 && projectCount == 0) {
            sb.append("(none)\n");
        } else {
            sb.append(globalCount).append(" global, ").append(projectCount).append(" project files\n");
        }

        Path globalMem = globalDir.resolve(DEFAULT_FILE);
        Path projectMem = projectDir.resolve(DEFAULT_FILE);
        if (Files.exists(globalMem)) {
            sb.append("  Global MEMORY.md:  ").append(lineCount(globalMem)).append(" lines\n");
        }
        if (Files.exists(projectMem)) {
            sb.append("  Project MEMORY.md: ").append(lineCount(projectMem)).append(" lines\n");
        }
        if (Files.isDirectory(projectDir)) {
            try (MemorySearchIndex index = new MemorySearchIndex(projectDir)) {
                index.open();
                long cutoff = System.currentTimeMillis() - DEFAULT_STALE_PRUNE_DAYS * 86_400_000L;
                MemorySearchIndex.UsageSummary summary = index.usageSummary(cutoff, 3);
                int indexed = indexedFileNames(projectDir).size();
                int orphans = Math.max(0, summary.activeCount() - indexed);
                sb.append("  Project typed:     ").append(summary.activeCount()).append(" active");
                if (summary.scopedCount() > 0) sb.append(", ").append(summary.scopedCount()).append(" scoped");
                if (summary.supersededCount() > 0) sb.append(", ").append(summary.supersededCount()).append(" superseded");
                if (summary.archivedCount() > 0) sb.append(", ").append(summary.archivedCount()).append(" archived");
                if (orphans > 0) sb.append(", ~").append(orphans).append(" unindexed");
                if (!summary.staleUnused().isEmpty()) {
                    sb.append(", ").append(summary.staleUnused().size()).append(" stale unused");
                }
                sb.append("\n");
            } catch (SQLException | IOException ignored) { }
        }

        return sb.toString();
    }

    // ========================================================================
    // Private helpers
    // ========================================================================

    private Path resolveMemoryDir(String scope, Path workDir) {
        return memoryDirectory(scope, workDir);
    }

    /**
     * Writes {@code content} to {@code target} atomically: the new bytes go into a sibling
     * temp file first, then a single rename swaps it into place. An in-place
     * {@code Files.writeString} rewrite that fails partway through (disk full, I/O error,
     * process killed) leaves the target truncated or corrupted — this is exactly what
     * happened to a production MEMORY.md index, losing hundreds of entries. Every memory
     * file write in this tool must go through here instead of writing the target directly.
     */
    static void writeAtomically(Path target, String content) throws IOException {
        Path dir = target.getParent();
        Path temporary = Files.createTempFile(dir, "." + target.getFileName() + ".", ".tmp");
        try {
            Files.writeString(temporary, content, StandardCharsets.UTF_8);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
            ScopedMemoryDelivery.invalidateCache(dir);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private String sanitizeFileName(String name) {
        Path fileName = Paths.get(name).getFileName();
        name = fileName != null ? fileName.toString() : name;
        if (!name.endsWith(".md")) {
            name = name + ".md";
        }
        return name;
    }

    private static String readFileQuietly(Path file, int maxLines) {
        if (!Files.exists(file)) return null;
        try {
            String content = Files.readString(file, StandardCharsets.UTF_8);
            if (content.isBlank()) return null;
            String[] lines = content.split("\n");
            if (lines.length > maxLines) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < maxLines; i++) {
                    sb.append(lines[i]).append("\n");
                }
                sb.append("\n... (").append(lines.length - maxLines)
                        .append(" more lines, use memory tool to read full file)");
                return sb.toString();
            }
            return content;
        } catch (IOException e) {
            return null;
        }
    }

    private static int countFiles(Path dir) {
        if (!Files.exists(dir)) return 0;
        try (var files = Files.list(dir)) {
            return (int) files.filter(p -> !Files.isDirectory(p)).count();
        } catch (IOException e) {
            return 0;
        }
    }

    private static int lineCount(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8).split("\n").length;
        } catch (IOException e) {
            return 0;
        }
    }

    // ---- Write-time alias & list-slot reconciliation (arXiv:2612.46553) ----

    private record ListMergeOutcome(String mergedBody, int preservedCount, int addedCount) { }

    /**
     * Find an existing active typed memory in {@code memDir} whose canonical name or declared
     * {@code aliases} matches the incoming {@code name} or any incoming alias (slug-normalized).
     */
    private static Path findAliasMatch(Path memDir, String memoryType, String name, List<String> incomingAliases)
            throws IOException {
        if (!Files.isDirectory(memDir)) return null;
        Set<String> needles = new LinkedHashSet<>();
        addNormalizedKey(needles, name);
        if (incomingAliases != null) {
            for (String a : incomingAliases) addNormalizedKey(needles, a);
        }
        if (needles.isEmpty()) return null;

        try (var stream = Files.list(memDir)) {
            List<Path> candidates = stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".md"))
                    .filter(p -> !DEFAULT_FILE.equalsIgnoreCase(p.getFileName().toString()))
                    .sorted()
                    .toList();
            for (Path candidate : candidates) {
                Frontmatter fm = parseFrontmatter(Files.readString(candidate, StandardCharsets.UTF_8));
                if (fm == null) continue;
                if (!"active".equalsIgnoreCase(fm.status)) continue;
                if (!memoryType.isEmpty() && !fm.type.isEmpty() && !memoryType.equalsIgnoreCase(fm.type)) {
                    continue;
                }
                Set<String> existingKeys = new LinkedHashSet<>();
                addNormalizedKey(existingKeys, fm.name);
                for (String a : fm.aliases) addNormalizedKey(existingKeys, a);
                for (String needle : needles) {
                    if (existingKeys.contains(needle)) {
                        return candidate;
                    }
                }
            }
        }
        return null;
    }

    private static void addNormalizedKey(Set<String> keys, String raw) {
        if (raw == null || raw.isBlank()) return;
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        keys.add(trimmed);
        String slugged = slug(trimmed);
        if (!slugged.isEmpty()) keys.add(slugged);
    }

    /**
     * Preserve existing non-empty items in a {@code multiplicity=list} memory body and append
     * incoming items not already present (case-insensitive, bullet-prefix normalized).
     */
    private static ListMergeOutcome mergeListSlotBody(String existingBody, String incomingBody) {
        List<String> preserved = new ArrayList<>();
        Set<String> seenNormalized = new LinkedHashSet<>();
        if (existingBody != null && !existingBody.isBlank()) {
            for (String rawLine : existingBody.split("\n")) {
                String trimmed = rawLine.trim();
                if (trimmed.isEmpty()) continue;
                String norm = normalizeListItem(trimmed);
                if (seenNormalized.add(norm)) {
                    preserved.add(trimmed);
                }
            }
        }
        int preservedCount = preserved.size();
        int addedCount = 0;
        if (incomingBody != null && !incomingBody.isBlank()) {
            for (String rawLine : incomingBody.split("\n")) {
                String trimmed = rawLine.trim();
                if (trimmed.isEmpty()) continue;
                String norm = normalizeListItem(trimmed);
                if (seenNormalized.add(norm)) {
                    preserved.add(trimmed);
                    addedCount++;
                }
            }
        }
        return new ListMergeOutcome(String.join("\n", preserved), preservedCount, addedCount);
    }

    private static String normalizeListItem(String line) {
        String s = line.trim();
        if (s.startsWith("- ") || s.startsWith("* ")) {
            s = s.substring(2).trim();
        }
        return s.replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    // ---- Frontmatter parsing (simple YAML subset) -------------------------

    static final class Frontmatter {
        String name = "";
        String description = "";
        String type = "";
        String status = "active";
        String multiplicity = "";
        String supersedes = "";
        List<String> aliases = new ArrayList<>();
        List<String> paths = new ArrayList<>();
        List<String> commands = new ArrayList<>();
        List<String> tags = new ArrayList<>();
        String body = "";
    }

    static Frontmatter parseFrontmatter(String content) {
        if (content == null || !content.startsWith("---")) return null;
        int firstNewline = content.indexOf('\n');
        if (firstNewline < 0) return null;
        int endMarker = content.indexOf("\n---", firstNewline);
        if (endMarker < 0) return null;
        String fmBlock = content.substring(firstNewline + 1, endMarker);
        int bodyStart = endMarker + 4;
        while (bodyStart < content.length()
                && (content.charAt(bodyStart) == '\n' || content.charAt(bodyStart) == '\r')) {
            bodyStart++;
        }
        Frontmatter fm = new Frontmatter();
        String currentListKey = null;
        for (String line : fmBlock.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            if (currentListKey != null && trimmed.startsWith("- ")) {
                String item = stripYamlQuotes(trimmed.substring(2).trim());
                if (!item.isEmpty()) addFrontmatterList(fm, currentListKey, item);
                continue;
            }
            currentListKey = null;
            int colon = line.indexOf(':');
            if (colon < 0) continue;
            String key = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String val = line.substring(colon + 1).trim();
            switch (key) {
                case "name" -> fm.name = stripYamlQuotes(val);
                case "description" -> fm.description = stripYamlQuotes(val);
                case "type" -> fm.type = stripYamlQuotes(val).toLowerCase(Locale.ROOT);
                case "status" -> {
                    String parsed = stripYamlQuotes(val).toLowerCase(Locale.ROOT);
                    if (!parsed.isEmpty()) fm.status = parsed;
                }
                case "multiplicity" -> fm.multiplicity = stripYamlQuotes(val).toLowerCase(Locale.ROOT);
                case "supersedes" -> fm.supersedes = stripYamlQuotes(val);
                case "aliases", "paths", "commands", "tags" -> {
                    if (val.isEmpty()) {
                        currentListKey = key;
                    } else {
                        String inner = val.startsWith("[") && val.endsWith("]")
                                ? val.substring(1, val.length() - 1).trim() : val;
                        if (!inner.isEmpty()) {
                            for (String part : inner.split(",")) {
                                String item = stripYamlQuotes(part);
                                if (!item.isEmpty()) addFrontmatterList(fm, key, item);
                            }
                        }
                    }
                }
                default -> { }
            }
        }
        fm.body = content.substring(bodyStart);
        return fm;
    }

    private static String stripYamlQuotes(String val) {
        if (val == null) return "";
        String s = val.trim();
        if (s.length() >= 2
                && ((s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"')
                || (s.charAt(0) == '\'' && s.charAt(s.length() - 1) == '\''))) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    private static void addFrontmatterList(Frontmatter fm, String key, String item) {
        switch (key) {
            case "aliases" -> fm.aliases.add(item);
            case "paths" -> fm.paths.add(item);
            case "commands" -> fm.commands.add(item);
            case "tags" -> fm.tags.add(item);
            default -> { }
        }
    }

    static String yamlEscape(String v) {
        if (v == null) return "";
        if (v.contains(":") || v.contains("#") || v.contains("\n")
                || v.startsWith(" ") || v.endsWith(" ")
                || v.startsWith("\"") || v.startsWith("'")) {
            return "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }
        return v;
    }

    private static String escapeMarkdown(String v) {
        return v.replace("[", "\\[").replace("]", "\\]");
    }

    static String slug(String name) {
        String s = name.toLowerCase()
                .replaceAll("[^a-z0-9]+", "_")
                .replaceAll("^_+|_+$", "");
        if (s.isEmpty()) s = "memory";
        if (s.length() > 60) s = s.substring(0, 60);
        return s;
    }
}
