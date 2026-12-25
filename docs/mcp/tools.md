# MCP Tool Reference

Kompile's MCP server (`kompile mcp-stdio` and `kompile serve` / SSE) exposes ~100 tools covering file I/O, code intelligence, builds, scripts, background processes, subagent delegation, knowledge graphs, crawls, memory, and cross-machine sources.

## Tool Profiles & Schema Optimization

Select a profile and schema compaction level when launching `kompile mcp-stdio`:

```bash
kompile mcp-stdio --profile=full --schema-level=compact --work-dir /path/to/project
```

### Profiles (`--profile`)

| Profile | Included tools | Typical use case |
| --- | --- | --- |
| `minimal` | `read`, `file_context`, `grep`, `glob`, `list` | Ultra-low-token read-only inspection (~1k tokens) |
| `explore` | `read`, `read_batch`, `file_context`, `grep`, `grep_batch`, `glob`, `list`, `explore`, `code_search`, `local_code_index`, `code_graph`, `graph_search`, `graph_reasoning_query`, `fetch_result`, `fetch_result_batch` | Read-only codebase & graph exploration (~2.5k tokens) |
| `core` | File I/O & batch edits (`read`, `read_batch`, `file_context`, `file_note`, `write`, `edit`, `edit_batch`, `patch`, `edit_patch`, `draft`, `draft_batch`), search (`grep`, `grep_batch`, `glob`, `list`, `explore`), `bash`, `fetch_result`, `fetch_result_batch`, workflow (`todowrite`, `todoread`, `todo_apply_batch`, `progress`, `memory`, `incident`), web (`webfetch`, `websearch`), custom MCP gateway (`mcp_tool_search`, `mcp_tool_call`) | Day-to-day coding without specialized graph/crawl/admin tools (~3k tokens) |
| `full` *(default)* | All registered tools (with dynamic group loading via `activate_tools`) | Full agent harness capabilities |

### Schema levels (`--schema-level`)

- `compact` *(default)* — strips verbose prose while keeping required parameter names, enums, and types.
- `aggressive` — shortest possible schema descriptions for tight context windows.
- `moderate` — balanced descriptions.
- `none` — full unabridged JSON schemas.

## Dynamic Tool Groups (`activate_tools`)

To avoid flooding an agent's context with 100+ tool schemas on turn 1, Kompile starts with a compact **core** surface plus the `activate_tools` meta-tool. Agents activate additional groups on demand (typically cutting schema tokens by 60–70%).

### Always-Active Core Tools

`read`, `file_context`, `write`, `edit`, `grep`, `glob`, `list`, `bash`, `memory`, `fetch_result`, `fetch_result_batch`, `poll`, `mcp_tool_search`, `mcp_tool_call`, `activate_tools`, `exit_plan_mode`, `progress`

*(In stdio hosts that supply their own native file tools, host-native overlap can be configured via worker tool surface policies.)*

### Dynamic Groups

| Group | Purpose | Tools |
| --- | --- | --- |
| `files` | Batch file I/O, patching, drafts, and file notes | `read_batch`, `edit_batch`, `edit_patch`, `patch`, `draft`, `draft_batch`, `grep_batch`, `explore`, `file_activity`, `file_note` |
| `code` | Semantic code search, indexes, LSP, and edit history | `code_search`, `code_graph`, `local_code_index`, `lsp`, `diff_index`, `graph_search`, `graph_reasoning_query` |
| `workflow` | Todos, hooks, onboarding, enforcer/judge/policy config, incidents | `todowrite`, `todoread`, `todo_apply_batch`, `onboarding`, `harness_manager`, `project_config`, `enforcer_config`, `policy_enforce`, `judge_control`, `hooks`, `config_archive`, `side_panel`, `dictation`, `ambient_garden`, `incident` |
| `web` | Web search, page fetch, and CDP browser control | `webfetch`, `websearch`, `browser` |
| `integrations` | Providers, messaging channels, peers, blob stores, unified sources | `channel`, `peer`, `sources`, `blob_store`, `harness_manager`, `onboarding` |
| `process` | Background processes, logs, watchdog, notifications, coordination | `process`, `process_log`, `process_notify`, `subprocess_watchdog`, `poll`, `server_mode`, `process_mining`, `edit_coordinator`, `sessions` |
| `delegation` | Subagents, parallel/quorum tasks, transcripts, roles, skills | `task`, `multi_task`, `quorum_task`, `subagent_resume`, `task_transcript`, `resolve_model`, `role_manager`, `skill_manager` |
| `history` | Transcript search, import/resume, tool-call catalog, insights | `transcript_search`, `conversation_import`, `sources`, `blob_store`, `resume`, `tool_call_catalog`, `insights` |
| `memory` | Persistent memory, semantic memory, RAG, and KB search | `memory`, `sources`, `incident`, `semantic_memory`, `rag_search`, `knowledge_search` |
| `crawl` | Folder-local and distributed model-backed crawl pipelines | `crawl_discover`, `model_runtime`, `pipeline`, `crawl_documents`, `crawl_source`, `crawl_control`, `crawl_result`, `knowledge_status`, `insights` |
| `graph_query` | Read-only knowledge graph search, verification, and explanations | `knowledge_graph`, `graph_search`, `graph_reason`, `graph_reasoning_query`, `ask_graph_query`, `ask_graph_verify`, `ask_graph_explain`, `ask_graph_explain_fused`, `ask_graph_synthesize`, `ask_graph_claim`, `insights` |
| `graph_analysis` | Probabilistic, Bayesian, PSL/MEBN, embeddings, simulation, forecasting | `graph_aggregate`, `graph_bayes`, `graph_centrality`, `graph_embeddings`, `graph_forecast`, `graph_psl`, `graph_simulate`, `ask_graph_mebn` |
| `graph_write` | Mutate, subscribe, configure extraction, or import/export knowledge graph state | `ask_graph_assert`, `ask_graph_retract`, `ask_graph_subscribe`, `graph_extraction`, `graph_import`, `graph_export` |
| `evaluation` | Test milestones, performance harnesses, built-in benchmarks, and agent evaluation | `test_milestone`, `insights`, `performance_harness`, `builtin_eval`, `eval` |
| `other` | Kompile home garbage collection and utilities | `gc`, `cost` |
| `custom` | User-defined tools loaded from `~/.kompile/tools/` and `.kompile/tools/` | `custom_<name>` |

> [!TIP]
> **Optional companion availability:** The `crawl`, `graph_query`, `graph_analysis`, and `graph_write` groups (and tools such as `graph_search`, `graph_extraction`, `ask_graph_*`, `crawl_source`, `pipeline`, and `model_runtime`) require either a running companion (`contextual-intelligence` on `:8083`, `crawl-manager` on `:8082`, `pipeline-serving`) or `local-runtime`. Calling `activate_tools` or invoking an optional tool before its companion is installed or started returns an actionable hint with the exact `kompile install <component>`, `kompile web --app <component>`, or `--url <server-url>` command needed. See **[Modular Companion Apps Quickstart](/getting-started/companion-modules)**.

### Additional Enforced Build & Script Tools

When Kompile's build and script enforcers are enabled, Kompile also exposes dedicated provenance-tracked tools:

- `build` — executes whitelisted build tools (`mvn`, `gradle`, `make`, `cmake`, `npm`, `cargo`, etc.) with commit/session provenance.
- `build_provenance` — queries recorded build runs and outcomes.
- `script_manager` & `script` — registers and executes reusable Python/Node/shell scripts cleanly without inline ad-hoc shell scripting.

## Tool Catalog by Domain

### File I/O, Batch Editing & Drafts

| Tool | Summary |
| --- | --- |
| <span id="tool-read" class="mcp-tool-anchor"></span>`read` / <span id="tool-read_batch" class="mcp-tool-anchor"></span>`read_batch` | Line-numbered file reads (supports `offset`/`limit` and `include_context`); `read_batch` reads multiple files in one call and satisfies read-before-edit for all of them. |
| <span id="tool-write" class="mcp-tool-anchor"></span>`write` | Create or overwrite a file (creates parent directories automatically). |
| <span id="tool-edit" class="mcp-tool-anchor"></span>`edit` / <span id="tool-edit_batch" class="mcp-tool-anchor"></span>`edit_batch` / <span id="tool-edit_patch" class="mcp-tool-anchor"></span>`edit_patch` | Exact string replacement; `edit_batch` and `edit_patch` apply atomic per-file multi-file edits in a single round-trip. |
| <span id="tool-patch" class="mcp-tool-anchor"></span>`patch` | Apply unified diff blobs, including file add/delete operations. |
| <span id="tool-draft" class="mcp-tool-anchor"></span>`draft` / <span id="tool-draft_batch" class="mcp-tool-anchor"></span>`draft_batch` | Stage, revise, rebase, apply, or revert off-tree Git-backed draft changes without mutating the working tree. See [Draft Workflow](/coding/draft-workflow). |
| <span id="tool-grep" class="mcp-tool-anchor"></span>`grep` / <span id="tool-grep_batch" class="mcp-tool-anchor"></span>`grep_batch` | Regex content search (`content`, `files`, or `count` modes, context lines, glob scoping). |
| <span id="tool-glob" class="mcp-tool-anchor"></span>`glob` / <span id="tool-list" class="mcp-tool-anchor"></span>`list` / <span id="tool-explore" class="mcp-tool-anchor"></span>`explore` | Recursive file globbing, non-recursive directory listing, and structured repository exploration. |
| <span id="tool-file_context" class="mcp-tool-anchor"></span>`file_context` / <span id="tool-file_note" class="mcp-tool-anchor"></span>`file_note` / <span id="tool-file_activity" class="mcp-tool-anchor"></span>`file_activity` | Contextual file summaries, persistent file notes, and multi-agent file-change notifications. See [File Context & Notes](/coding/file-context). |

### Code Intelligence & Language Servers

| Tool | Summary |
| --- | --- |
| <span id="tool-lsp" class="mcp-tool-anchor"></span>`lsp` | Real language-server queries across 45+ languages (`definition`, `references`, `hover`, `symbols`, `workspace_symbols`, `rename` with `dry_run=true` default, `diagnostics`, fail-closed `check` edit gate, and `servers` lifecycle). See [LSP](/coding/lsp). |
| <span id="tool-local_code_index" class="mcp-tool-anchor"></span>`local_code_index` | Build, refresh, and query the offline SQLite FTS5 semantic & symbol code index. See [Local Code Index](/coding/code-index). |
| <span id="tool-code_search" class="mcp-tool-anchor"></span>`code_search` / <span id="tool-code_graph" class="mcp-tool-anchor"></span>`code_graph` | Semantic code search and call/dependency graph traversal. |
| <span id="tool-diff_index" class="mcp-tool-anchor"></span>`diff_index` | Search, filter, and sort historical coding-agent edits and unified diffs. See [Diff Index](/coding/diff-index). |

### Execution, Builds & Background Processes

| Tool | Summary |
| --- | --- |
| <span id="tool-bash" class="mcp-tool-anchor"></span>`bash` | System commands (git, services, shell utilities) subject to active enforcer & resource policies. |
| <span id="tool-build" class="mcp-tool-anchor"></span>`build` / <span id="tool-build_provenance" class="mcp-tool-anchor"></span>`build_provenance` | Sanctioned build-tool execution (`mvn`, `gradle`, `npm`, `cargo`, `cmake`, etc.) with commit/session provenance tracking. |
| <span id="tool-script" class="mcp-tool-anchor"></span>`script` / <span id="tool-script_manager" class="mcp-tool-anchor"></span>`script_manager` | Register and invoke reusable Python, Node, or shell scripts cleanly. |
| <span id="tool-process" class="mcp-tool-anchor"></span>`process` | Launch, list (searchable & paginated), inspect status/output/stream, monitor, notify, or kill background processes. See [Monitors & Background Control](/concepts/monitors). |
| <span id="tool-process_log" class="mcp-tool-anchor"></span>`process_log` / <span id="tool-process_notify" class="mcp-tool-anchor"></span>`process_notify` | Tail/read/search/grep managed process & runtime logs; subscribe to cross-session process exit wakes. |
| <span id="tool-subprocess_watchdog" class="mcp-tool-anchor"></span>`subprocess_watchdog` | Resource admission and limits for pooled crawl/model child processes. |
| <span id="tool-edit_coordinator" class="mcp-tool-anchor"></span>`edit_coordinator` | Acquire/release multi-agent file locks (`register_edits` / `release_edits`), FIFO named locks, edit-lock monitors, and peer messaging. See [Edit Coordinator & Message Bus](/concepts/edit-coordinator-message-bus). |
| <span id="tool-poll" class="mcp-tool-anchor"></span>`poll` | Check status or retrieve output of asynchronous `_background: true` tool calls. |
| <span id="tool-process_mining" class="mcp-tool-anchor"></span>`process_mining` / <span id="tool-server_mode" class="mcp-tool-anchor"></span>`server_mode` | Inspect process execution traces/timelines and query or toggle Kompile server runtime mode. |

### Delegation, Todos & Progress

| Tool | Summary |
| --- | --- |
| <span id="tool-task" class="mcp-tool-anchor"></span>`task` / <span id="tool-multi_task" class="mcp-tool-anchor"></span>`multi_task` / <span id="tool-quorum_task" class="mcp-tool-anchor"></span>`quorum_task` | Launch single subagents, parallel fan-out tasks, or multi-voter quorum consensus tasks across configured agents (`kompile`, `claude`, `codex`, `gemini`, `opencode`, `agy`). |
| <span id="tool-task_transcript" class="mcp-tool-anchor"></span>`task_transcript` | Inspect parent/child task trees and live output tails of running or completed subagents. |
| <span id="tool-subagent_resume" class="mcp-tool-anchor"></span>`subagent_resume` | List and continue durable child subagent conversations with any agent. |
| <span id="tool-progress" class="mcp-tool-anchor"></span>`progress` | Post or read throwaway per-transcript progress reports (newest 50 kept; enforced at subagent exit). |
| <span id="tool-todowrite" class="mcp-tool-anchor"></span>`todowrite` / <span id="tool-todoread" class="mcp-tool-anchor"></span>`todoread` / <span id="tool-todo_apply_batch" class="mcp-tool-anchor"></span>`todo_apply_batch` | Manage structured session task lists with filtering, sorting, pagination, and batch updates. |
| <span id="tool-role_manager" class="mcp-tool-anchor"></span>`role_manager` / <span id="tool-skill_manager" class="mcp-tool-anchor"></span>`skill_manager` / <span id="tool-resolve_model" class="mcp-tool-anchor"></span>`resolve_model` | Manage agent roles, skills ([Skills & Templates](/concepts/skills-and-templates)), and live model/provider resolution. |

### Memory, History, Sources & Observability

| Tool | Summary |
| --- | --- |
| <span id="tool-memory" class="mcp-tool-anchor"></span>`memory` / <span id="tool-semantic_memory" class="mcp-tool-anchor"></span>`semantic_memory` / <span id="tool-ambient_garden" class="mcp-tool-anchor"></span>`ambient_garden` | Persistent project & global Markdown memory, semantic vector recall, and background memory maintenance. See [Persistent Memory](/concepts/memory). |
| <span id="tool-transcript_search" class="mcp-tool-anchor"></span>`transcript_search` / <span id="tool-conversation_import" class="mcp-tool-anchor"></span>`conversation_import` / <span id="tool-resume" class="mcp-tool-anchor"></span>`resume` / <span id="tool-sessions" class="mcp-tool-anchor"></span>`sessions` | Full-text transcript search, importing external CLI conversations, listing saved sessions, and resuming or switching vendors. See [Import & Resume](/concepts/import-and-resume). |
| <span id="tool-sources" class="mcp-tool-anchor"></span>`sources` / <span id="tool-peer" class="mcp-tool-anchor"></span>`peer` / <span id="tool-blob_store" class="mcp-tool-anchor"></span>`blob_store` | Unified cross-machine harness sources, encrypted TLS peer sync, and remote archive/transcript blob stores. |
| <span id="tool-insights" class="mcp-tool-anchor"></span>`insights` / <span id="tool-tool_call_catalog" class="mcp-tool-anchor"></span>`tool_call_catalog` / <span id="tool-cost" class="mcp-tool-anchor"></span>`cost` | Read-only analytics over judge verdicts, tool latency/token usage, test milestones, crawl jobs, and dollar/quota cost ([Cost Estimation](/concepts/cost-estimation)). |
| <span id="tool-test_milestone" class="mcp-tool-anchor"></span>`test_milestone` / <span id="tool-incident" class="mcp-tool-anchor"></span>`incident` / <span id="tool-performance_harness" class="mcp-tool-anchor"></span>`performance_harness` / <span id="tool-builtin_eval" class="mcp-tool-anchor"></span>`builtin_eval` / <span id="tool-eval" class="mcp-tool-anchor"></span>`eval` | Record and query verified test milestones ([Test Milestones](/coding/test-milestones)), structured incident ledgers, performance harness runs, built-in benchmark suites, and custom agent evaluations ([Running Evaluations](/concepts/running-evals) · [Guardrails & Evaluation](/concepts/guardrails-and-evaluation)). |
| <span id="tool-gc" class="mcp-tool-anchor"></span>`gc` | Dry-run report and controlled cleanup of Kompile home stores (interactive sessions only; denied to subagents). See [Disk Space & GC](/concepts/gc-and-storage). |

### Crawling, Pipelines & Knowledge Graphs

| Tool | Summary |
| --- | --- |
| <span id="tool-crawl_discover" class="mcp-tool-anchor"></span>`crawl_discover` / <span id="tool-crawl_source" class="mcp-tool-anchor"></span>`crawl_source` / <span id="tool-crawl_documents" class="mcp-tool-anchor"></span>`crawl_documents` / <span id="tool-crawl_control" class="mcp-tool-anchor"></span>`crawl_control` / <span id="tool-crawl_result" class="mcp-tool-anchor"></span>`crawl_result` | Discover pipeline capabilities, run single-source or batch document/connector crawls (including `dryRun: true` previews), monitor/cancel jobs ([Crawl Jobs](/concepts/crawl-jobs)), and inspect results. |
| <span id="tool-pipeline" class="mcp-tool-anchor"></span>`pipeline` / <span id="tool-model_runtime" class="mcp-tool-anchor"></span>`model_runtime` / <span id="tool-vlm_model_definition" class="mcp-tool-anchor"></span>`vlm_model_definition` | Author, validate, test, and run `UnifiedPipelineDefinition` chains ([Pipelines](/cli/pipelines)); bootstrap, import, convert (`ONNX`/`TF`/`Keras`/`GGUF`/`SafeTensors` → `.sdz`), optimize models, and register reusable VLM definitions. |
| <span id="tool-knowledge_search" class="mcp-tool-anchor"></span>`knowledge_search` / <span id="tool-knowledge_status" class="mcp-tool-anchor"></span>`knowledge_status` / <span id="tool-rag_search" class="mcp-tool-anchor"></span>`rag_search` | Query project-local or server-backed RAG ([Information Retrieval](/concepts/information-retrieval)) and knowledge bases. |
| <span id="tool-knowledge_graph" class="mcp-tool-anchor"></span>`knowledge_graph` / <span id="tool-graph_search" class="mcp-tool-anchor"></span>`graph_search` / <span id="tool-graph_reason" class="mcp-tool-anchor"></span>`graph_reason` / <span id="tool-graph_reasoning_query" class="mcp-tool-anchor"></span>`graph_reasoning_query` | Discover fact sheets and predicates, search graph neighborhoods, trace reasoning, and run curated ontology actions (`ontology_readiness`, `search_terms`, `get_term`, `find_concept_path`, `check_answerable` offline & remote; plus `certify_ontology`, `list_metrics`, `validate_sql`, `export_ontology`, `import_ontology`, `derive_sql_ontology` on server). |
| <span id="tool-ask_graph_verify" class="mcp-tool-anchor"></span>`ask_graph_verify` / <span id="tool-ask_graph_query" class="mcp-tool-anchor"></span>`ask_graph_query` / <span id="tool-ask_graph_explain" class="mcp-tool-anchor"></span>`ask_graph_explain` / <span id="tool-ask_graph_explain_fused" class="mcp-tool-anchor"></span>`ask_graph_explain_fused` / <span id="tool-ask_graph_synthesize" class="mcp-tool-anchor"></span>`ask_graph_synthesize` / <span id="tool-ask_graph_claim" class="mcp-tool-anchor"></span>`ask_graph_claim` / <span id="tool-ask_graph_mebn" class="mcp-tool-anchor"></span>`ask_graph_mebn` | Verify claims (`SUPPORTED`/`REFUTED`/`UNKNOWN`), run `?variable` pattern queries, explain derivation trees, run MEBN inference, and synthesize grounded answers. |
| <span id="tool-ask_graph_assert" class="mcp-tool-anchor"></span>`ask_graph_assert` / <span id="tool-ask_graph_retract" class="mcp-tool-anchor"></span>`ask_graph_retract` / <span id="tool-ask_graph_subscribe" class="mcp-tool-anchor"></span>`ask_graph_subscribe` / <span id="tool-graph_extraction" class="mcp-tool-anchor"></span>`graph_extraction` / <span id="tool-graph_import" class="mcp-tool-anchor"></span>`graph_import` / <span id="tool-graph_export" class="mcp-tool-anchor"></span>`graph_export` | Assert/retract facts, subscribe to graph changes, inspect/control entity extraction config & schema presets (`status`, `get_config`, `update_config`, `list_presets`, `apply_preset`, `list_models`, `get_fallback`, `update_fallback`, `extract`, `extract_and_persist`), and import/export portable `.kgraph` bundles. |
| <span id="tool-graph_aggregate" class="mcp-tool-anchor"></span>`graph_aggregate` / <span id="tool-graph_bayes" class="mcp-tool-anchor"></span>`graph_bayes` / <span id="tool-graph_centrality" class="mcp-tool-anchor"></span>`graph_centrality` / <span id="tool-graph_embeddings" class="mcp-tool-anchor"></span>`graph_embeddings` / <span id="tool-graph_forecast" class="mcp-tool-anchor"></span>`graph_forecast` / <span id="tool-graph_psl" class="mcp-tool-anchor"></span>`graph_psl` / <span id="tool-graph_simulate" class="mcp-tool-anchor"></span>`graph_simulate` | Run aggregation, Bayesian inference, centrality, KGE embeddings, forecasting, PSL, and simulation over the graph. |

### Harness Config, Guardrails, Hooks & UI

| Tool | Summary |
| --- | --- |
| <span id="tool-onboarding" class="mcp-tool-anchor"></span>`onboarding` / <span id="tool-harness_manager" class="mcp-tool-anchor"></span>`harness_manager` / <span id="tool-project_config" class="mcp-tool-anchor"></span>`project_config` | Inspect current harness state (`explain`), configure providers/MCP wiring, and update project-level configuration. See [Customize Your Harness](/getting-started/customize-harness-with-agent). |
| <span id="tool-enforcer_config" class="mcp-tool-anchor"></span>`enforcer_config` / <span id="tool-policy_enforce" class="mcp-tool-anchor"></span>`policy_enforce` / <span id="tool-judge_control" class="mcp-tool-anchor"></span>`judge_control` | Manage tool enforcer rules ([Enforcer](/concepts/enforcer)), deterministic turn-boundary policies ([Policy Enforcement](/cli/policy-enforce)), and supervisory judge controls. |
| <span id="tool-hooks" class="mcp-tool-anchor"></span>`hooks` / <span id="tool-config_archive" class="mcp-tool-anchor"></span>`config_archive` | Manage `PreToolUse` / `PostToolUse` lifecycle hooks ([Tool Hooks](/cli/hooks)) and snapshot/restore configuration archives. |
| <span id="tool-side_panel" class="mcp-tool-anchor"></span>`side_panel` / <span id="tool-dictation" class="mcp-tool-anchor"></span>`dictation` / <span id="tool-spin" class="mcp-tool-anchor"></span>`spin` | Render rich side-panel cards, control voice dictation, and inspect/build/qualify custom Kompile spins ([Spins](/cli/spins)). |

### Web, Channels, Caching & MCP Gateway

| Tool | Summary |
| --- | --- |
| <span id="tool-webfetch" class="mcp-tool-anchor"></span>`webfetch` / <span id="tool-websearch" class="mcp-tool-anchor"></span>`websearch` / <span id="tool-browser" class="mcp-tool-anchor"></span>`browser` | Fetch web URLs as readable text, run cited web searches, and drive a CDP browser for inspection and screenshots. |
| <span id="tool-channel" class="mcp-tool-anchor"></span>`channel` | Send and receive messages across configured messaging channels and integrations. |
| <span id="tool-fetch_result" class="mcp-tool-anchor"></span>`fetch_result` / <span id="tool-fetch_result_batch" class="mcp-tool-anchor"></span>`fetch_result_batch` | Page through or regex-filter cached large tool outputs (`ref:ID`) without re-running tools. |
| <span id="tool-mcp_tool_search" class="mcp-tool-anchor"></span>`mcp_tool_search` / <span id="tool-mcp_tool_call" class="mcp-tool-anchor"></span>`mcp_tool_call` | Search and invoke tools exposed by connected external or custom MCP servers ([Custom MCP Servers](/mcp/custom-servers)). |
| <span id="tool-activate_tools" class="mcp-tool-anchor"></span>`activate_tools` / <span id="tool-exit_plan_mode" class="mcp-tool-anchor"></span>`exit_plan_mode` | Dynamically load additional tool groups into the session and exit read-only planning mode with an approval summary. |

## Large Output Caching & Async Calls

- **Reference handles (`ref:ID`)**: Large tool outputs are automatically cached instead of flooding the context window (`[Full result cached as ref:ID — N chars, M lines]`). Page through them with `fetch_result(result_id="ID", offset=1, limit=80)` or filter matching lines with `fetch_result(result_id="ID", pattern="error")`. Use `fetch_result_batch` to read multiple handles or slices in a single call.
- **Background execution**: Pass `_background: true` to any tool call to receive a task ID immediately and retrieve the result later with `poll`.
