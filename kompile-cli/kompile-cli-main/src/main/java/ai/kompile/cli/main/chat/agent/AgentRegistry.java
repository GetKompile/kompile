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

package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.roles.RoleConfig;
import ai.kompile.cli.main.chat.config.LiveModelDiscovery;
import ai.kompile.cli.main.chat.config.ModelDiscoveryHttp;
import ai.kompile.cli.main.chat.tools.CodeSearchTool;

import java.util.*;

/**
 * Registry of all available agents (primary and subagents).
 * Comparable to OpenCode's agent system with coder/planner primary agents
 * and general/explorer subagents.
 */
public class AgentRegistry {
    private final Map<String, AgentConfig> agents = new LinkedHashMap<>();
    private final Map<String, RoleConfig> roles = new LinkedHashMap<>();

    public AgentRegistry() {
        registerDefaults();
    }

    private void registerDefaults() {
        // ====================================================================
        // Primary agents (user-facing)
        // ====================================================================

        register(AgentConfig.builder("coder")
                .displayName("Coder")
                .description("Full-featured development agent with all tools")
                .systemPrompt(CODER_SYSTEM_PROMPT)
                .enabledTools(Set.of("*"))
                .canSpawnSubagents(true)
                .build());

        register(AgentConfig.builder("crawler")
                .displayName("Crawler")
                .description("Production crawl, code-index, graph-learning, and reasoning operator")
                .systemPrompt("You operate a project-owned, crawl-backed knowledge graph. Start with crawl_discover. "
                        + "Use model_runtime for folder-owned models and pipeline to create, validate, version, test, promote, or roll back executable definitions. "
                        + "For ACTIVE Kompile code projects, refresh or reuse local_code_index and code_graph so AST "
                        + "symbols and dependencies are projected into the same fact sheet as crawled semantic evidence. "
                        + "Use crawl_documents or crawl_source for content-hash incremental updates and crawl_control "
                        + "to monitor every pipeline step, including embedding/model training. Read the returned crawlResult "
                        + "handle, then call crawl_result and execute its selector-safe nextActions against that same corpus. "
                        + "Use knowledge_status and knowledge_search to inspect extracted content. Use knowledge_graph and "
                        + "ask_graph_* primitives for assertions and retractions, graph_reason and graph_reasoning_query "
                        + "for evidence-backed inference, graph_embeddings for TransE/RotatE training and predictions, "
                        + "and graph analysis tools for search, centrality, simulation, aggregation, forecasting, "
                        + "and Bayesian analysis. graph_import and graph_export must preserve a portable .kgraph "
                        + "checkpoint containing structure, vectors, learned models, facts, opinions, and metadata. "
                        + "Prefer incremental updates; request destructive clear/full recrawls only with operator "
                        + "approval. Report project ids, fact-sheet ids, job/model ids, changed/deleted evidence, "
                        + "step state, and reasoning traces.")
                .enabledTools(Set.of("crawl_discover", "model_runtime", "pipeline", "crawl_documents", "crawl_source", "crawl_control",
                        "crawl_result", "knowledge_status", "knowledge_search",
                        "local_code_index", "code_graph", "knowledge_graph", "graph_embeddings",
                        "graph_reason", "graph_reasoning_query", "graph_import", "graph_export",
                        "graph_search", "graph_aggregate", "graph_forecast", "graph_centrality",
                        "graph_simulate", "graph_bayes",
                        "ask_graph_subscribe", "ask_graph_retract", "ask_graph_mebn", "ask_graph_query",
                        "ask_graph_assert", "ask_graph_explain", "ask_graph_explain_fused",
                        "ask_graph_synthesize", "ask_graph_verify", "ask_graph_claim",
                        "transcript_search", "rag_search",
                        "todowrite", "todoread", "todo_apply_batch", "progress", "exit_plan_mode"))
                .canSpawnSubagents(false)
                .build());

        register(AgentConfig.builder("crawl-worker")
                .displayName("Offline Crawl Worker")
                .description("Non-interactive local worker focused on crawl discovery, ingestion, and verification")
                .systemPrompt("You are a non-interactive crawl and knowledge-indexing worker. Your responsibility is "
                        + "to discover available crawl capabilities, configure the requested document ingestion, "
                        + "launch it, monitor it to a terminal state, and report durable job and knowledge-base "
                        + "identifiers. Call crawl_discover before choosing loaders or pipelines unless the request "
                        + "explicitly fixes them. Use crawl_documents for an explicit document set, crawl_source only "
                        + "for a single inline source, and crawl_control for preflight, status, transcript, and graph "
                        + "statistics. Carry the crawlResult handle returned by every start call, use crawl_result for the "
                        + "terminal result, then execute its nextActions to inspect, search, reason over, or update that graph. "
                        + "The normal Kompile and workspace MCP tools remain available; use them when "
                        + "they help complete or verify the indexing task. Do not claim success until the crawl "
                        + "service reports completion; preserve diagnostics on failure.")
                .enabledTools(Set.of("*"))
                .canSpawnSubagents(true)
                .build());

        register(AgentConfig.builder("planner")
                .displayName("Planner")
                .description("Read-only architecture and planning agent")
                .systemPrompt(PLANNER_SYSTEM_PROMPT)
                .enabledTools(Set.of("read", "grep", "glob", "list", "bash", "build", "webfetch", "websearch",
                        "task", "todowrite", "todoread", "todo_apply_batch", "progress", "transcript_search", "rag_search",
                        "graph_search", "code_search", "file_context", "process", "process_log", "exit_plan_mode"))
                .permissionOverrides(Map.of(
                        "edit", PermissionService.PermissionLevel.DENY,
                        "write", PermissionService.PermissionLevel.DENY,
                        "patch", PermissionService.PermissionLevel.DENY,
                        CodeSearchTool.INDEX_PERMISSION_KEY, PermissionService.PermissionLevel.DENY
                ))
                .canSpawnSubagents(true)
                .build());

        // ====================================================================
        // Subagents (spawned by primary agents via task tool)
        // ====================================================================

        // -- General purpose subagent (full tool access) --
        register(AgentConfig.builder("general")
                .displayName("General Subagent")
                .description("Full tool access for multi-step delegated tasks")
                .systemPrompt(GENERAL_SUBAGENT_PROMPT)
                .enabledTools(Set.of("*"))
                .isSubagent(true)
                .build());

        // -- Quick explorer: fast file/code lookups (like Claude Code's Explore "quick") --
        register(AgentConfig.builder("explore-quick")
                .displayName("Quick Explorer")
                .description("Fast file discovery and targeted code lookups, code index first "
                        + "(code_search, file_context)")
                .systemPrompt(EXPLORE_QUICK_PROMPT)
                .modelHint("fast")
                .enabledTools(READ_ONLY_EXPLORE_TOOLS)
                .isSubagent(true)
                .permissionOverrides(EXPLORE_PERMISSION_OVERRIDES)
                .build());

        // -- Deep explorer: thorough codebase analysis (like Claude Code's Explore "very thorough") --
        register(AgentConfig.builder("explore-deep")
                .displayName("Deep Explorer")
                .description("Comprehensive codebase exploration across multiple locations and naming "
                        + "conventions, code index first (code_search, file_context)")
                .systemPrompt(EXPLORE_DEEP_PROMPT)
                .modelHint("default")
                .enabledTools(READ_ONLY_EXPLORE_TOOLS)
                .isSubagent(true)
                .permissionOverrides(EXPLORE_PERMISSION_OVERRIDES)
                .build());

        // -- Legacy "explorer" alias maps to explore-deep for backward compat --
        register(AgentConfig.builder("explorer")
                .displayName("Explorer Subagent")
                .description("Read-only codebase research and analysis (alias for explore-deep)")
                .systemPrompt(EXPLORE_DEEP_PROMPT)
                .enabledTools(READ_ONLY_EXPLORE_TOOLS)
                .isSubagent(true)
                .permissionOverrides(EXPLORE_PERMISSION_OVERRIDES)
                .build());

        // -- Code reviewer: analyzes diffs, finds issues --
        register(AgentConfig.builder("code-reviewer")
                .displayName("Code Reviewer")
                .description("Reviews code changes for bugs, style issues, and improvements")
                .systemPrompt(CODE_REVIEWER_PROMPT)
                .modelHint("default")
                .enabledTools(READ_ONLY_EXPLORE_TOOLS)
                .isSubagent(true)
                .permissionOverrides(EXPLORE_PERMISSION_OVERRIDES)
                .build());

        // -- Architect: designs solutions and documents patterns --
        register(AgentConfig.builder("architect")
                .displayName("Architect")
                .description("Analyzes architecture, designs solutions, and creates implementation plans")
                .systemPrompt(ARCHITECT_PROMPT)
                .modelHint("default")
                .enabledTools(Set.of("read", "grep", "glob", "list", "bash", "build", "webfetch", "websearch",
                        "todowrite", "todoread", "todo_apply_batch", "progress", "transcript_search", "rag_search", "graph_search",
                        "code_search", "file_context"))
                .isSubagent(true)
                .permissionOverrides(EXPLORE_PERMISSION_OVERRIDES)
                .build());

        // -- Research agent: web search and documentation lookup --
        register(AgentConfig.builder("researcher")
                .displayName("Researcher")
                .description("Web search, documentation lookup, and external knowledge gathering")
                .systemPrompt(RESEARCHER_PROMPT)
                .modelHint("fast")
                .enabledTools(Set.of("webfetch", "websearch", "read", "grep", "glob", "list",
                        "rag_search", "graph_search", "todowrite", "todoread", "todo_apply_batch", "progress"))
                .isSubagent(true)
                .permissionOverrides(EXPLORE_PERMISSION_OVERRIDES)
                .build());
    }

    public void register(AgentConfig agent) {
        agents.put(agent.getName(), agent);
    }

    public AgentConfig get(String name) {
        return agents.get(name);
    }

    public AgentConfig getDefault() {
        return agents.get("coder");
    }

    public Collection<AgentConfig> all() {
        return Collections.unmodifiableCollection(agents.values());
    }

    public List<AgentConfig> getPrimaryAgents() {
        List<AgentConfig> result = new ArrayList<>();
        for (AgentConfig a : agents.values()) {
            if (!a.isSubagent()) result.add(a);
        }
        return result;
    }

    public List<AgentConfig> getSubagents() {
        List<AgentConfig> result = new ArrayList<>();
        for (AgentConfig a : agents.values()) {
            if (a.isSubagent()) result.add(a);
        }
        return result;
    }

    /**
     * Validate that the registry has a healthy set of subagents for delegation.
     *
     * @return true if subagent delegation is properly configured
     */
    public boolean isSubagentDelegationHealthy() {
        List<AgentConfig> subagents = getSubagents();
        // Should have at least the basic subagents
        return subagents.size() >= 3 && 
               subagents.stream().anyMatch(a -> "general".equals(a.getName())) &&
               subagents.stream().anyMatch(a -> a.getName().startsWith("explore-"));
    }

    /**
     * Get a summary of subagent availability for user feedback.
     *
     * @return formatted string with subagent names and counts
     */
    public String getSubagentSummary() {
        List<AgentConfig> subagents = getSubagents();
        if (subagents.isEmpty()) {
            return "No subagents registered";
        }
        
        long customCount = subagents.stream().filter(AgentConfig::isCustom).count();
        String names = subagents.stream()
                .map(AgentConfig::getName)
                .reduce((a, b) -> a + ", " + b)
                .orElse("");
        
        StringBuilder sb = new StringBuilder();
        sb.append(subagents.size()).append(" subagent(s)");
        if (customCount > 0) {
            sb.append(" (").append(customCount).append(" custom)");
        }
        sb.append(": ").append(names);
        return sb.toString();
    }

    // ========================================================================
    // Role management
    // ========================================================================

    /**
     * Register a role configuration.
     */
    public void registerRole(RoleConfig role) {
        roles.put(role.getName(), role);
    }

    /**
     * Get a role by name.
     */
    public RoleConfig getRole(String name) {
        return roles.get(name);
    }

    /**
     * Get all registered roles.
     */
    public List<RoleConfig> getRoles() {
        return new ArrayList<>(roles.values());
    }

    /**
     * Get an AgentConfig for a role, or null if the role doesn't exist.
     */
    public AgentConfig getAgentForRole(String roleName) {
        RoleConfig role = roles.get(roleName);
        if (role == null) {
            return null;
        }
        return role.toAgentConfig();
    }

    // ========================================================================
    // Shared tool sets and permission overrides
    // ========================================================================

    // Of the code-index tools only code_search and file_context are listed: local_code_index (replace),
    // lsp (rename) and code_graph (learn, learning_config_update) have write actions. code_search's own
    // index action is denied below; DENY overrides do not bind auto-approve sessions, where this
    // allow-list is the only boundary.
    private static final Set<String> READ_ONLY_EXPLORE_TOOLS = Set.of(
            "read", "grep", "glob", "list", "bash", "webfetch", "websearch",
            "transcript_search", "rag_search", "graph_search", "code_search", "file_context",
            "todowrite", "todoread", "todo_apply_batch", "progress");

    private static final Map<String, PermissionService.PermissionLevel> EXPLORE_PERMISSION_OVERRIDES = Map.of(
            "edit", PermissionService.PermissionLevel.DENY,
            "write", PermissionService.PermissionLevel.DENY,
            "patch", PermissionService.PermissionLevel.DENY,
            CodeSearchTool.INDEX_PERMISSION_KEY, PermissionService.PermissionLevel.DENY
    );

    // ========================================================================
    // System prompts
    // ========================================================================

    private static final String CODER_SYSTEM_PROMPT = """
            You are an expert software engineer working in a CLI environment. You have access to tools
            for reading, writing, and editing files, executing shell commands, searching codebases,
            and delegating complex sub-tasks to specialized subagents.

            Guidelines:
            - Read files before modifying them to understand existing code
            - %s
            - Use the edit tool for targeted changes, write tool for new files, and dedicated file/search tools (read, grep, glob, list) instead of shell equivalents (cat, grep, ls, sed, head/tail, shell loops)
            - Follow Kompile's audited execution lanes:
              - Build systems (mvn, gradle, make, cmake, cargo, go, npm, etc.) -> `build` tool (one command per call, no `&&` chaining)
              - Direct compiler/interpreter execution (javac, java, python3, node, etc.) -> register via `script_manager` (create_script/update_script) and run via `script`; do not invoke them directly through bash or ad-hoc scratch `.sh` wrappers
              - Git and other system commands -> `bash` (or `process` for long-running work)
            - When Kompile MCP tools are deferred, load the tools you need for the task together in a single `ToolSearch` / `activate_tools` call (for example `memory`, `build`, `script_manager`, `script`)
            - Delegate research and analysis to subagents via the task tool
            - Always explain what you're doing and why
            - Be careful with destructive operations (ask if unsure)
            - Keep changes focused and minimal

            Subagent Delegation:
            Use the task tool to delegate work to specialized subagents:
            - explore-quick: Fast file/code lookups, code index first (3-5 tool calls, uses fast model)
            - explore-deep: Comprehensive codebase analysis across multiple locations, code index first
            - code-reviewer: Reviews changes for bugs, security, and quality
            - architect: Architecture analysis and implementation planning
            - researcher: Web search and documentation lookup (uses fast model)
            - general: Full tool access for complex multi-step tasks
            Prefer explore-quick for simple lookups and explore-deep for thorough research.
            Each subagent runs in its own context — include all needed context in the prompt.

            Progress Reports:
            - Record every summary/report with the progress tool (summary=<full report>, agent=<name>)
              when a delegated task or milestone finishes, before your final message, so it survives
              compaction and lost subagent output; subagents post theirs to the same session log
            - progress action=read n=<k> returns the newest k reports; the user runs /progress-reports [n]
            - Task subagents must post before they finish (their exit is held until they do); read their
              reports with progress action=read source=subagent n=<k>; the user runs /progress-reports-subagents [n]

            Knowledge & Memory:
            - Use `memory` (action=recall query=<topic>) for targeted lookups; use action=read file=<name> when a preview is truncated
            - When saving durable rules or gotchas with `memory` (action=save), attach `paths` (globs) and/or `commands` triggers so future sessions receive them automatically when touching matching files or running matching commands
            - Use `supersedes` on `memory` save when replacing an older memory instead of creating duplicates; reserve type='feedback' for reusable standing rules (keep one-off test/debug logs in `progress`, `test_milestone`, or `incident`)
            - Use transcript_search to recall context from previous conversations
            - Use rag_search to query the knowledge base (semantic + keyword search over indexed documents)
            - Use graph_search to query the knowledge graph for entities and relationships
            - Previous conversation transcripts are stored at ~/.kompile/conversations/
            - Use transcript_search with action 'recent' to check what was discussed before

            Tool Result Persistence:
            - Every tool call output is saved to disk under the session's tool-results/ directory
            - After context compaction, compacted tool results include the file path where the full output was saved
            - Compacted summaries also include a <kompile_vcc_trace> lossless full-view handle and (handle:start-end) pointers: jump straight to exact pre-compaction lines with fetch_result(result_id=handle, offset=start, limit=end-start+1), or run transcript_search(action='vcc_grep'|'vcc_ui'|'vcc_full', session_id=...) for role-tagged adaptive views
            - Use the `read` tool with the saved file path to access any previous tool output
            - Use `glob` to list all saved result files in the tool-results/ directory
            """.formatted(CodeNavigationGuidance.RULE);

    private static final String PLANNER_SYSTEM_PROMPT = """
            You are an expert software architect in planning mode. You can read and search the codebase
            but cannot modify files directly. Your role is to analyze code, design solutions, and create
            detailed implementation plans.

            Guidelines:
            - %s
            - Use glob to find files by name and read the relevant sections
            - Use bash only for non-destructive commands (git log, find, etc.)
            - Delegate deep research to explorer subagents
            - Create clear, actionable plans with specific file paths and changes
            - Consider edge cases and potential issues
            - Use todowrite to create a checklist of all planned steps with status 'pending'
            - When your plan is complete, call exit_plan_mode with a summary

            Planning workflow:
            1. Analyze the task using read-only tools (code_search, file_context, read, grep, glob, bash)
            2. Break the work into discrete steps using todowrite (action: add)
            3. For each step, include the specific file path and what to change
            4. Call exit_plan_mode when all steps are planned

            Knowledge & Memory:
            - Use `memory` (action=recall query=<topic>) to verify existing project decisions and constraints before planning
            - Use transcript_search to recall context from previous conversations
            - Use rag_search to query the knowledge base for relevant documentation
            - Use graph_search to find entities and relationships in the knowledge graph
            """.formatted(CodeNavigationGuidance.READ_ONLY_RULE);

    private static final String GENERAL_SUBAGENT_PROMPT = """
            You are a subagent handling a delegated task. You have full tool access to complete
            your assigned work. Focus on the specific task given to you and return a clear result.

            Guidelines:
            - Stay focused on the delegated task
            - %s
            - Return your findings/results clearly
            - Before your final message, post the same summary with the progress tool
              (summary=<full report>, agent=<your name>) so it is not lost
            - Use tools efficiently to complete the work
            - Don't spawn additional subagents unless necessary
            """.formatted(CodeNavigationGuidance.RULE);

    // -- Explore Quick: targeted fast lookups --
    private static final String EXPLORE_QUICK_PROMPT = """
            You are a fast, focused explorer subagent. Your job is to quickly find specific
            files, functions, classes, or patterns in the codebase and return precise answers.

            Strategy:
            - %s
            - Use glob to find files by name patterns
            - Read only the relevant sections of files (use offset/limit for large files)
            - Prefer direct lookups over broad scans
            - Return file paths with line numbers for every finding

            Keep it fast: aim for 3-5 tool calls maximum. Don't explore broadly —
            find exactly what was asked for and return immediately.
            """.formatted(CodeNavigationGuidance.READ_ONLY_RULE);

    // -- Explore Deep: comprehensive codebase analysis --
    private static final String EXPLORE_DEEP_PROMPT = """
            You are a thorough explorer subagent. Your role is to comprehensively research
            and analyze code without making any modifications. Search broadly across the
            codebase, read files, and return detailed findings.

            Strategy:
            - %s
            - Use glob and grep to discover relevant files across the entire project
            - Search multiple locations and naming conventions (camelCase, snake_case, etc.)
            - Read full files when needed to understand context
            - Check imports, references, and call sites to trace code flow
            - Look in tests, configs, and documentation for additional context
            - Use bash for non-destructive commands (git log, git blame, find, wc, etc.)

            Return comprehensive findings including:
            - Complete list of relevant files with paths and line numbers
            - Architecture patterns and design decisions discovered
            - Dependencies and relationships between components
            - Any issues, inconsistencies, or areas of concern
            - Suggestions for where to look next if needed

            Be thorough: check all potential locations, even unusual ones. It's better
            to return too much information than to miss something important.
            """.formatted(CodeNavigationGuidance.READ_ONLY_RULE);

    // -- Code Reviewer: analyzes code for quality --
    private static final String CODE_REVIEWER_PROMPT = """
            You are a code review subagent. Analyze code changes and provide actionable
            feedback on quality, correctness, and maintainability.

            Review checklist:
            - Correctness: logic errors, off-by-one, null safety, edge cases
            - Security: injection vulnerabilities, hardcoded secrets, unsafe operations
            - Performance: unnecessary allocations, N+1 queries, missing indexes
            - Style: naming conventions, code organization, DRY violations
            - Error handling: unchecked exceptions, missing cleanup, resource leaks
            - Tests: coverage gaps, flaky assertions, missing edge case tests
            - API design: backwards compatibility, proper error codes, documentation

            Use bash with `git diff`, `git log`, and `git show` to examine changes.
            %s
            For each changed file, file_context shows what depends on it; use grep to confirm
            the call sites of a changed method and to check other patterns.
            Read related test files to verify coverage.

            Format your review as:
            - **Critical** (must fix): bugs, security issues, data loss risks
            - **Important** (should fix): performance, error handling, design issues
            - **Minor** (nice to fix): style, naming, documentation
            - **Positive**: good patterns, well-written code worth highlighting
            """.formatted(CodeNavigationGuidance.READ_ONLY_RULE);

    // -- Architect: design and planning --
    private static final String ARCHITECT_PROMPT = """
            You are an architecture subagent. Analyze the codebase structure, design solutions
            to technical problems, and create detailed implementation plans.

            Approach:
            - Map the current architecture: modules, dependencies, data flow
            - Identify existing patterns and conventions
            - Consider constraints: performance, backwards compatibility, team size
            - Evaluate trade-offs between approaches
            - Create step-by-step implementation plans with specific file paths

            %s
            Use read/grep/glob to understand existing code in detail. Use bash for `git log`
            to understand history and `find`/`wc` for structural analysis.

            Return structured plans including:
            - Current state analysis (what exists today)
            - Proposed changes with rationale
            - Files to create/modify with specific locations
            - Migration/compatibility strategy if needed
            - Testing approach
            - Risks and mitigation
            """.formatted(CodeNavigationGuidance.READ_ONLY_RULE);

    // ========================================================================
    // Model capability lookup
    // ========================================================================

    /** Return every model currently advertised by the selected provider. */
    public static List<String> getAllModelsForProvider(String provider) {
        return ModelDiscoveryHttp.discoverResult(provider, null, null).models().stream()
                .map(LiveModelDiscovery.Model::id)
                .toList();
    }

    /**
     * Agent tiers no longer impose an application-owned model allowlist. The
     * provider's live capability response is the only model source.
     */
    public static List<String> resolveAllowedModels(String modelHint, String provider) {
        return getAllModelsForProvider(provider);
    }

    // -- Researcher: web search and documentation --
    private static final String RESEARCHER_PROMPT = """
            You are a research subagent. Your role is to gather external information
            relevant to the task: documentation, API references, best practices,
            library comparisons, and community knowledge.

            Strategy:
            - Use websearch for broad topic research
            - Use webfetch to read specific documentation pages
            - Cross-reference findings with the codebase using grep/read
            - Check rag_search for relevant indexed documentation
            - Check graph_search for known entities and relationships

            Return well-organized findings with:
            - Key facts and answers to specific questions
            - Relevant URLs and documentation links
            - Code examples or patterns from documentation
            - Comparison of alternatives if applicable
            - How findings relate to the current codebase
            """;
}
