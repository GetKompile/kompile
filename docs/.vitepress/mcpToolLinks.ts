/**
 * VitePress markdown-it plugin that automatically turns inline-code references
 * to Kompile MCP tools (e.g. `read`, `edit_batch`, `lsp action=check`,
 * `mcp__kompile__process`, `read(include_context=true)`) into clickable links
 * pointing to their canonical entry in `/mcp/tools#tool-<name>`.
 */

export const MCP_TOOLS: Record<string, string> = {
  // File I/O, Batch Editing & Drafts
  read: 'Line-numbered file reads (supports offset/limit and include_context)',
  read_batch: 'Read multiple files in one call and satisfy read-before-edit for all of them',
  write: 'Create or overwrite a file (auto-creates parent directories)',
  edit: 'Exact string replacement with automatic whitespace/indentation recovery',
  edit_batch: 'Apply atomic per-file exact edits across multiple files in one call',
  edit_patch: 'Apply per-file unified diff hunks atomically across multiple files',
  patch: 'Apply unified diff blobs, including file add/delete operations',
  draft: 'Stage, revise, rebase, apply, or revert off-tree Git-backed draft changes',
  draft_batch: 'Batch-manage multiple off-tree Git-backed drafts in one call',
  grep: 'Regex content search with content, files, or count modes and glob scoping',
  grep_batch: 'Run multiple regex content searches in a single call',
  glob: 'Recursive file search by name or path glob pattern',
  list: 'Non-recursive directory listing with sizes and modification times',
  explore: 'Structured repository exploration and architecture summaries',
  file_context: 'Bounded read-only file dossier combining declarations, graph edges, notes, and incidents',
  file_note: 'Pin durable warnings, invariants, and rationales to specific files',
  file_activity: 'Track multi-agent file reads/writes and change notifications',

  // Code Intelligence & Language Servers
  lsp: 'Language-server intelligence (definition, references, rename, diagnostics, fail-closed check gate)',
  local_code_index: 'Build, refresh, and query the offline SQLite FTS5 semantic & symbol code index',
  code_search: 'Semantic and blended code search across indexed repositories',
  code_graph: 'Call, dependency, and blast-radius graph traversal',
  diff_index: 'Search, filter, and sort historical coding-agent edits and draft diffs',

  // Execution, Builds & Background Processes
  bash: 'System commands (git, services, shell utilities) subject to enforcer & resource policies',
  build: 'Sanctioned build-tool execution (mvn, gradle, npm, cargo, cmake, etc.) with provenance',
  build_provenance: 'Query recorded build runs, commands, commits, and outcomes',
  script: 'Execute registered reusable Python, Node, or shell scripts',
  script_manager: 'Register, inspect, and manage reusable workspace scripts',
  process: 'Launch, list, inspect, stream, monitor, notify, or kill background processes',
  process_log: 'Tail, read, search, and grep managed process and runtime logs',
  process_notify: 'Subscribe to cross-session terminal-state process wake notifications',
  subprocess_watchdog: 'Resource admission and limits for pooled crawl/model child processes',
  edit_coordinator: 'Multi-agent file locks, FIFO named locks, edit-lock monitors, and peer messaging',
  poll: 'Check status or retrieve output of asynchronous _background: true tool calls',
  process_mining: 'Inspect process execution timelines and workflow traces',
  server_mode: 'Query or toggle Kompile server runtime mode',

  // Delegation, Todos & Progress
  task: 'Launch a single subagent task across configured coding agents',
  multi_task: 'Fan out independent parallel subagent tasks and collect results',
  quorum_task: 'Run multi-voter quorum consensus tasks across independent agents',
  task_transcript: 'Inspect parent/child task trees and live output tails of subagents',
  subagent_resume: 'List and continue durable child subagent conversations',
  progress: 'Post or read per-transcript progress reports (enforced at subagent exit)',
  todowrite: 'Create, append, update, or delete structured session task items',
  todoread: 'Read, filter, sort, and paginate structured session task lists',
  todo_apply_batch: 'Apply multiple todo list mutations atomically in one call',
  role_manager: 'Create, inspect, and manage custom agent roles and tool surfaces',
  skill_manager: 'Discover, inspect, install, and manage Kompile skills',
  resolve_model: 'Resolve live provider/model aliases, defaults, and routing rules',

  // Memory, History, Sources & Observability
  memory: 'Persistent project and global Markdown memory, typed memories, and recall',
  semantic_memory: 'Semantic vector recall over stored memories and session knowledge',
  ambient_garden: 'Background memory gardening, deduplication, and staleness maintenance',
  transcript_search: 'Full-text search across local and imported session transcripts',
  conversation_import: 'Import conversations from external CLI agents into Kompile',
  resume: 'Resume previous sessions or switch vendors mid-conversation',
  sessions: 'List, inspect, and manage active or saved chat sessions',
  sources: 'Query and manage unified cross-machine harness sources',
  peer: 'Manage encrypted TLS peer sync and cross-machine collaboration',
  blob_store: 'Store and retrieve remote archive and transcript blobs',
  insights: 'Read-only analytics over judge verdicts, tool usage, test milestones, and crawl jobs',
  tool_call_catalog: 'Inspect tool-call usage counts, latencies, errors, and token impact',
  cost: 'Inspect session and rolling-window dollar spend, cache ratio, and quota usage',
  test_milestone: 'Record and query verified test milestones stamped with Git HEAD',
  incident: 'Record, query, and verify structured project incident ledgers',
  performance_harness: 'Run and track structured benchmark and performance harness suites',
  eval: 'Run agent evaluations and guardrail verification checks',
  gc: 'Dry-run report and controlled cleanup of Kompile home storage',

  // Crawling, Pipelines & Knowledge Graphs
  crawl_discover: 'Discover available crawl pipelines, connectors, and extractor capabilities',
  crawl_source: 'Run a single-source crawl (file, URL, or text) or dryRun preview',
  crawl_documents: 'Run batch document or connector crawl jobs into a knowledge base',
  crawl_control: 'Monitor, pause, resume, or cancel active crawl jobs',
  crawl_result: 'Inspect completed crawl job summaries, extracted entities, and diagnostics',
  pipeline: 'Author, validate, version, test, and run UnifiedPipelineDefinition chains',
  model_runtime: 'Bootstrap, import, convert, and optimize local models',
  vlm_model_definition: 'Register and manage reusable local vision-language model (VLM) definitions',
  knowledge_search: 'Query project-local or server-backed knowledge bases',
  knowledge_status: 'Check indexing health, document counts, and knowledge base status',
  rag_search: 'Hybrid dense + BM25 retrieval-augmented search over indexed documents',
  knowledge_graph: 'Discover fact sheets, list predicates, and inspect knowledge graph structure',
  graph_search: 'Search graph entities, relations, and neighborhoods',
  graph_reason: 'Verify a fact or explain an entity with evidence and reasoning trace',
  graph_reasoning_query: 'Run structured reasoning queries over the knowledge graph',
  ask_graph_verify: 'Verify a claim (SUPPORTED/REFUTED/UNKNOWN) with plain-English evidence',
  ask_graph_query: 'Run ?variable pattern queries over projected knowledge graph facts',
  ask_graph_explain: 'Step-by-step derivation tree explaining which rules and facts fired',
  ask_graph_explain_fused: 'Fused multi-signal explanation combining symbolic rules and neural scores',
  ask_graph_synthesize: 'Synthesize grounded answers from verified graph facts and evidence',
  ask_graph_claim: 'Submit and evaluate structured claims against the knowledge graph',
  ask_graph_mebn: 'Run Multi-Entity Bayesian Network (MEBN) relational inference queries',
  ask_graph_assert: 'Assert new facts into a knowledge graph fact sheet',
  ask_graph_retract: 'Retract asserted facts from a knowledge graph fact sheet',
  ask_graph_subscribe: 'Subscribe to live knowledge graph mutations and updates',
  graph_extraction: 'Inspect and control entity/relationship extraction config, schema presets, fallback policies, and multi-agent extraction',
  graph_import: 'Import portable .kgraph bundles into the active knowledge base',
  graph_export: 'Export a knowledge graph fact sheet as a portable .kgraph bundle',
  graph_aggregate: 'Compute aggregations and summary statistics across graph entities and relations',
  graph_bayes: 'Run Bayesian belief propagation over probabilistic graph predicates',
  graph_centrality: 'Compute node centrality and structural importance scores',
  graph_embeddings: 'Query and inspect KGE (knowledge graph embedding) vectors and similarity',
  graph_forecast: 'Forecast temporal trends and projected link probabilities over the graph',
  graph_psl: 'Run Probabilistic Soft Logic (PSL) inference over weighted rules',
  graph_simulate: 'Simulate counterfactual scenarios and rule changes on the graph',

  // Harness Config, Guardrails, Hooks & UI
  onboarding: 'Inspect harness setup (explain) or preview/apply onboarding configuration',
  harness_manager: 'Manage harness profiles, providers, MCP wiring, and runtime settings',
  project_config: 'Inspect and update project-level Kompile configuration',
  enforcer_config: 'Inspect and update tool enforcer rules and deflection monitoring',
  policy_enforce: 'Manage deterministic policy enforcement rules injected at turn boundaries',
  judge_control: 'Configure and control the supervisory LLM judge for turn/tool review',
  hooks: 'Create, list, edit, and remove PreToolUse / PostToolUse lifecycle hooks',
  config_archive: 'Snapshot, diff, export, and restore Kompile configuration archives',
  side_panel: 'Render structured cards, previews, and custom content in the chat side panel',
  dictation: 'Control voice dictation input and transcription settings',
  spin: 'Inspect, validate, build, upgrade, rollback, and qualify custom Kompile spins',

  // Web, Channels, Caching & MCP Gateway
  webfetch: 'Fetch a web page or document URL and return readable text',
  websearch: 'Search the web and return cited summaries',
  browser: 'Control a headless/CDP browser for navigation, screenshots, and inspection',
  channel: 'Send and receive messages across configured messaging channels',
  fetch_result: 'Page through or regex-filter a cached large tool output (ref:ID)',
  fetch_result_batch: 'Fetch multiple cached ref:ID slices or regex filters in one call',
  mcp_tool_search: 'Search tools exposed by connected external or custom MCP servers',
  mcp_tool_call: 'Invoke a tool on a connected external or custom MCP server via the gateway',
  activate_tools: 'Dynamically load additional Kompile MCP tool groups into the session',
  exit_plan_mode: 'Exit read-only planning mode and present the plan for user approval'
}

/**
 * Single-word tool names that can also appear in prose/tables as OAuth scopes,
 * CI jobs, build profiles, or sub-action verbs when written bare.
 */
const AMBIGUOUS_BARE_TOOLS = new Set([
  'list',
  'build',
  'read',
  'write',
  'edit',
  'pipeline',
  'spin',
  'eval',
  'resume',
  'sessions',
  'channel'
])

/**
 * Bare sibling code tokens that signal an action-verb or OAuth-scope list
 * rather than a list of MCP tools.
 */
const NON_TOOL_SIBLING_TOKENS = new Set([
  'get',
  'set',
  'unset',
  'add',
  'remove',
  'delete',
  'validate',
  'upgrade',
  'rollback',
  'qualify',
  'identity',
  'bundle_installer',
  'show',
  'create',
  'cancel',
  'pause',
  'start',
  'stop'
])

const NON_TOOL_FOLLOWING_RE =
  /^\s+(?:scopes?|matrix|jobs?|profiles?|steps?|targets?|flags?|subcommands?|commands?|scripts?|directories?|dirs?|files?|artifacts?|outputs?|mode|only|tab|column|button)\b/i

const NON_TOOL_PRECEDING_RE =
  /(?:^|[\s(])(?:bare|AOT|action|subcommand|flag|scope|profile|option|verb|method|slash command)\s+$/i

const EXPLICIT_SUBCOMMANDS_RE =
  /^(?:mcp__kompile__)?([a-z][a-z0-9_]*)(?:$|\s+[a-z][a-z0-9_]*=|\s+(?:list|status|launch|output|stream|kill|monitor|unmonitor|monitors|notify|unnotify|notifications|report|clean|apply|create|revise|rebase|revert|show|list_fact_sheets|list_predicates)\b|\()/

const UNAMBIGUOUS_TOOL_RE =
  /^(?:mcp__kompile__)?([a-z][a-z0-9_]*)(?:$|\s+[a-z][a-z0-9_]*=|\s+[a-z][a-z0-9_]*(?:\s|$)|\()/

const CATALOG_ANCHOR_RE = /id="tool-[a-z0-9_]+"/

interface MarkdownToken {
  type: string
  tag: string
  nesting: number
  content: string
  children: MarkdownToken[] | null
  attrSet(name: string, value: string): void
}

interface MarkdownStateCore {
  tokens: MarkdownToken[]
  env?: { relativePath?: string }
  Token: new (type: string, tag: string, nesting: number) => MarkdownToken
}

interface MarkdownItLike {
  core: {
    ruler: {
      after(
        afterName: string,
        ruleName: string,
        fn: (state: MarkdownStateCore) => void
      ): void
    }
  }
}

function matchTool(
  rawCode: string
): { toolId: string; isBare: boolean } | null {
  const trimmed = rawCode.trim()
  if (!trimmed || trimmed.includes('/') || trimmed.startsWith('-')) {
    return null
  }

  const isNamespaced = trimmed.startsWith('mcp__kompile__')
  const candidate = isNamespaced ? trimmed.slice('mcp__kompile__'.length) : trimmed
  const firstWord = candidate.match(/^([a-z][a-z0-9_]*)/)?.[1]
  if (!firstWord || !Object.prototype.hasOwnProperty.call(MCP_TOOLS, firstWord)) {
    return null
  }

  const isUnambiguous =
    firstWord.includes('_') || !AMBIGUOUS_BARE_TOOLS.has(firstWord)
  const re = isUnambiguous ? UNAMBIGUOUS_TOOL_RE : EXPLICIT_SUBCOMMANDS_RE
  if (!re.test(trimmed)) {
    return null
  }

  const isBare = !isNamespaced && trimmed === firstWord
  return { toolId: firstWord, isBare }
}

function hasAdjacentNonToolSibling(
  children: MarkdownToken[],
  index: number
): boolean {
  const sepRe = /^[\s,/|·•]*(?:and|or)?[\s,/|·•]*$/i
  for (const dir of [-1, 1] as const) {
    let i = index + dir
    while (i >= 0 && i < children.length) {
      const tok = children[i]
      if (tok.type === 'code_inline') {
        if (NON_TOOL_SIBLING_TOKENS.has(tok.content.trim())) {
          return true
        }
        i += dir
        continue
      }
      if (tok.type === 'text' && sepRe.test(tok.content)) {
        i += dir
        continue
      }
      break
    }
  }
  return false
}

function isPrecededByCatalogAnchor(
  children: MarkdownToken[],
  index: number
): boolean {
  for (let i = index - 1; i >= 0; i--) {
    const prev = children[i]
    if (prev.type === 'html_inline') {
      if (CATALOG_ANCHOR_RE.test(prev.content)) {
        return true
      }
      if (prev.content.trim() === '</span>') {
        continue
      }
      return false
    }
    if (prev.type === 'strong_open' || prev.type === 'em_open') {
      continue
    }
    if (prev.type === 'text' && prev.content.trim() === '') {
      continue
    }
    return false
  }
  return false
}

function getAdjacentText(
  children: MarkdownToken[],
  index: number,
  direction: -1 | 1
): string {
  for (let i = index + direction; i >= 0 && i < children.length; i += direction) {
    const tok = children[i]
    if (tok.type === 'text') {
      return tok.content
    }
    if (
      tok.type === 'strong_open' ||
      tok.type === 'strong_close' ||
      tok.type === 'em_open' ||
      tok.type === 'em_close'
    ) {
      continue
    }
    break
  }
  return ''
}

export function mcpToolLinksPlugin(md: MarkdownItLike): void {
  md.core.ruler.after('inline', 'mcp_tool_links', (state) => {
    const relPath = state.env?.relativePath || ''
    const isMcpDoc = relPath.startsWith('mcp/')
    let headingDepth = 0

    for (const token of state.tokens) {
      if (token.type === 'heading_open') {
        headingDepth++
        continue
      }
      if (token.type === 'heading_close') {
        headingDepth = Math.max(0, headingDepth - 1)
        continue
      }
      if (headingDepth > 0 || token.type !== 'inline' || !token.children) {
        continue
      }

      const children = token.children
      const rewritten: MarkdownToken[] = []
      let linkDepth = 0
      let changed = false

      for (let i = 0; i < children.length; i++) {
        const child = children[i]
        if (child.type === 'link_open') {
          linkDepth++
          rewritten.push(child)
          continue
        }
        if (child.type === 'link_close') {
          linkDepth = Math.max(0, linkDepth - 1)
          rewritten.push(child)
          continue
        }

        if (child.type !== 'code_inline' || linkDepth > 0) {
          rewritten.push(child)
          continue
        }

        if (isPrecededByCatalogAnchor(children, i)) {
          rewritten.push(child)
          continue
        }

        const matched = matchTool(child.content)
        if (!matched) {
          rewritten.push(child)
          continue
        }

        const { toolId, isBare } = matched
        if (!isMcpDoc && isBare && AMBIGUOUS_BARE_TOOLS.has(toolId)) {
          const prevText = getAdjacentText(children, i, -1)
          const nextText = getAdjacentText(children, i, 1)
          if (
            hasAdjacentNonToolSibling(children, i) ||
            NON_TOOL_PRECEDING_RE.test(prevText) ||
            NON_TOOL_FOLLOWING_RE.test(nextText)
          ) {
            rewritten.push(child)
            continue
          }
        }

        const linkOpen = new state.Token('link_open', 'a', 1)
        linkOpen.attrSet('href', `/mcp/tools#tool-${toolId}`)
        linkOpen.attrSet('class', 'mcp-tool-link')
        linkOpen.attrSet('title', `MCP tool: ${toolId} — ${MCP_TOOLS[toolId]}`)

        const linkClose = new state.Token('link_close', 'a', -1)

        rewritten.push(linkOpen, child, linkClose)
        changed = true
      }

      if (changed) {
        token.children = rewritten
      }
    }
  })
}
