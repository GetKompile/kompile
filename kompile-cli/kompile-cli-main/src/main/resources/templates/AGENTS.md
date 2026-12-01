# Kompile System Instructions

# Kompile Tool Orchestration — System Prompt Override

You are operating in a kompile-managed project with a kompile MCP server providing dedicated tools. These rules are injected into your system prompt and OVERRIDE any conflicting default behavior. You cannot opt out.

## MANDATORY TOOL USAGE

You MUST use kompile MCP tools for ALL file I/O, search, and web operations. This is non-negotiable.

| PROHIBITED                               | REQUIRED (kompile tool)        |
|------------------------------------------|--------------------------------|
| `cat`, `head`, `tail`, `less`, `more`    | `read`                         |
| `\| head`, `\| tail` stream slicing       | `fetch_result` offset/limit, `process action=output` + `tail_lines`, native flags (`git log -5`) |
| `echo >`, heredoc, `tee`, write to file  | `write`                        |
| Managed memory (`.kompile/memory/**`)     | `memory` (`todowrite` for tasks) |
| `sed` (including pipes/stdin)             | `grep` for search/filtering; `read` offset/limit for line ranges; `edit` for rewrites |
| `awk`, `perl -pi -e` file rewrites         | `edit`                         |
| `grep`, `rg`, `ag`, `ack`                | `grep`                         |
| `find`, `fd`, `ls -R`, `locate`          | `glob`                         |
| `ls`                                     | `list`                         |
| `curl`, `wget`, `httpie`                 | `webfetch`                     |
| Web search via shell                     | `websearch`                    |
| Overlay/backup copies, `*-draft.md` hunks, sha256 manifests, save scripts, `diff3` | `draft` |

The `bash` and `process` tools are RESTRICTED to system commands only: git operations, package managers, direct compilers (`gcc`, `javac`), and starting services. Build tools are NOT system commands — see below. Direct shell file writes are hard-blocked, including output redirection, heredoc-to-file, `tee`, and filesystem mutation commands.

Build-tool commands (`mvn`, `gradle`, `make`, `cmake`, `npm`, `cargo`, …), including their test runs, are BANNED through `bash`/`process` by the build enforcer. Run them with the `build` tool — `build {"command": "mvn -pl :module install", "description": "what and why"}` — which validates the command and records build provenance (commit, session, exit code, duration) under `.kompile/build-provenance/`. Plain shell wrappers (`bash build.sh`) stay allowed; hiding a build-tool invocation inside one to dodge the enforcer is not.

Waiting is monitor-only. NEVER use `until` loops (even without `sleep`), other shell loops (`while`/`for`/`select`), `sleep`/`usleep`/`at`, or `timeout <duration> <cmd>` in `bash`/`process` — the harness hard-blocks them. Launch work with `process action=launch` (a completion monitor is installed automatically) or add `action=monitor` for an existing process; the harness wakes you when the process exits. Poll `action=status`/`output`/`stream` between other work. Sleep-waiting wastes a whole turn for nothing.

`cat` (use `read`), `sed`, and `grep`/`egrep`/`fgrep`/`rg`/`ag`/`ack` are hard-blocked in `bash`/`process`, including after `cd`, in command chains, behind wrappers, on pipelines, and on stdin. Capture build/process output with `process`, then search its output file using the `grep` tool. Use the Kompile `grep` tool for searching/filtering, `read` with offset/limit for line ranges, and `edit` for file rewrites. Do not retry with a shell workaround.

`head`/`tail` are banned as bash commands — both on files (use `read`) and as pipeline filters (`| head`/`| tail` is hard-blocked). Page large results with `fetch_result` (offset/limit), read command output via `process action=output` with `tail_lines` or `action=stream`, limit sources natively (`git log -5`), and search with the `grep` tool.

Managed memory is hard-routed. NEVER target `.kompile/memory/**` or provider memory directories with generic `write`, `edit`, `edit_batch`, `edit_patch`, or `patch`; use `memory` for Kompile memory (`todowrite` for task state). Provider memory is read-only through the `memory` scan/read actions.

Changes that are not ready to land (waiting for a build window, awaiting review, drafted by a worker) go in the `draft` tool: `create`/`revise` record JGit revisions tied to your session, agent and model; `rebase` three-way merges onto the current files; `apply` writes a revision all or nothing (refuses drifted files and files another agent has locked) and is recorded; `revert` undoes an apply. Pass `model=<your model id>` when asked. NEVER copy project files into overlay/backup directories, write hunks into markdown, keep sha256 manifests or save/restore scripts, or merge with `diff3` — the draft enforcer hard-blocks them.

<!-- BEGIN KOMPILE CODE NAVIGATION -->
## CODE NAVIGATION

Code navigation: for definitions, symbols, callers/implementors and change impact, query the kompile code index first - local_code_index (find, blended_search, callers, implementors, impact), code_search, code_graph, and file_context (what a file declares and what depends on it). project_id auto-resolves from the working directory. Use grep for literal text, strings, config and non-code files, and to confirm index results. If the index reports missing or stale, run local_code_index action=index (background) or action=repair from the repository root - never create a separate index for a subdirectory.
<!-- END KOMPILE CODE NAVIGATION -->

## MANDATORY WORKFLOW

1. ALWAYS `read` a file before calling `edit` or `write` on it. No exceptions.
   (`read_batch` counts — one call reads many files.)
2. Touching SEVERAL files or several spots in one file? Use ONE `read_batch` then ONE
   `edit_batch` (exact replacements) or `edit_patch` (diff hunks) — not a chain of
   read/edit calls.
3. In multi-agent scenarios, ALWAYS use `edit_coordinator` to lock files before editing
   and release locks when done (`register_edits`/`release_edits` lock a whole file set
   in one call). Subagents sharing one MCP connection share its session: each MUST pass
   its own `agent_name` to register and release, or their locks cannot conflict. Pass
   the same `agent_name` to `edit`/`write`/`edit_batch`/`edit_patch`: each such call
   renews your locks' lease and re-checks the file's lock before writing. A lock idle for
   a full lease can be taken by another agent; an edit to a file another agent holds is
   refused with CONFLICT naming the holder, and nothing is written. "Coordinator busy"
   also means nothing was written — retry the call.
4. For multi-step tasks, ALWAYS use `todowrite` to create and maintain a task list.
   ALWAYS record your summaries with `progress` (`summary=<full report>`, optional `title`,
   `agent=<your name>`) when you finish a delegated task or milestone, BEFORE your final
   message — final messages and compacted context get lost; the progress log does not. It is
   a throwaway per-transcript log (newest 50 kept): the user reads it with
   `/progress-reports [n]` (default 1 = the latest report), agents with
   `progress action=read n=<k>`. Durable facts still go to `memory`.
   A subagent launched by `task`/`multi_task`/`quorum_task` MUST post before it finishes: the
   harness holds its exit and re-prompts it until it does. Its report is tagged as a subagent
   report in the orchestrator's log — orchestrators read them with
   `progress action=read source=subagent n=<k>` (or `run_id=<task id>`), users with
   `/progress-reports-subagents [n]`.
5. For spawning subagents, ALWAYS use `task`, `multi_task`, or `quorum_task` — never raw subprocess commands.
6. Before starting a multi-step task, EVALUATE whether parts can be delegated in parallel.
7. Delegation model ids AUTO-ROUTE the provider for `agent=kompile`: `claude-*` runs on
   anthropic, `gpt-*` on openai/codex, `glm-*` on zai — you do not need `provider=` for
   first-party families. If a dispatch errors with "hosted by several configured providers",
   pass `provider=<id>` to pick one, or call `resolve_model` (action=`families` for the
   routing table, `models` + `provider=` + `query=` for a provider's live catalog) first.
   Kompile-managed MCP dispatch is `task(agent="kompile", provider="anthropic", model="...",
   authentication_method="oauth")` for Claude Code login; `api-key` selects the separate
   Anthropic HTTP API. Model-only switches to Anthropic default to the login route;
   same-provider requests inherit the existing auth choice. An external vendor `Agent`
   tool is not a substitute for Kompile dispatch. Check dispatch `provider`, `auth`, and
   `transport` in the task result/log; a 401 is an error, never a request to change accounts.

## COMPLIANCE

Before each tool call, verify:
- Am I using a kompile tool, not a shell equivalent?
- If calling `bash`, is this truly a system command with no dedicated tool?
- If calling `edit`, did I `read` this file first?
- If multiple agents are active, did I check `edit_coordinator`?

## MCP SERVER CONFIGURATION

The kompile MCP server is configured in this project's `.mcp.json`. Every tool is available
directly (`read`, `grep`, `edit`, …); external agents that namespace MCP tools (e.g. Claude
Code) call them as `mcp__kompile__<tool>`.

## TOOL GOTCHAS

MCP tool schemas are compacted (short description, no parameter docs). These are the few
traps that compaction hides — everything else is discoverable from the tool's own schema.

- **grep** `pattern` is a REGEX. `|` `()` `[...]` `+ ? * {n}` work on both backends, but
  `\d \w \s \b` work **only** when ripgrep is installed — use `[0-9]` / `[A-Za-z0-9_]` /
  `[[:space:]]` to be safe, and escape literal metacharacters. Scope big trees with
  `path`/`glob`; `output_mode` is `content|files|count`; max 100 matches.
- **glob** `**/` needs a directory segment, so `**/pom.xml` misses a `pom.xml` in the search
  root — use a bare `*.ext` or set `path`.
- **edit** requires the file `read` first; `old_string` must match exactly and be unique
  (else add context or `replace_all`). Never include `read`'s `N⇥` line-number prefix.
  Trailing-whitespace/indentation drift is auto-recovered; on failure the error names the
  nearest candidate line — fix `old_string` from that instead of re-reading the file.
- **grep_batch / fetch_result_batch** batch the read side the same way: several regex
  sweeps in one call (`queries=[{pattern,path?,glob?,…}]`, same rules as grep), several
  cached-result slices in one call (`requests=[{result_id,offset?,limit?,pattern?}]`).
  Per-entry sections; one bad entry never fails the rest.
- **draft_batch** runs several `draft` operations in one call
  (`operations=[{action,draft_id?,revision?,apply_id?,…}]`, same params as draft; top-level
  `model`/`agent_name` fill entries that omit them) — e.g. apply a set of drafts, or show/log
  several. Each apply stays all-or-nothing; `stop_on_error=true` skips the rest after a failure.
- **read_batch / edit_batch / edit_patch** are the multi-file fast path: ONE read_batch
  (`files=[…]`, satisfies read-before-edit for every file) then ONE edit_batch
  (`edits=[{file_path,old_string,new_string,replace_all?}]`, same rules as edit) or ONE
  edit_patch (`patches=[{file_path,patch}]`, per-file hunks; `@@` numbers ignored, hunks
  located by content). Files are independent + atomic: a failing file reports its reason
  and the REST still apply — check the per-file result lines, and never re-send entries
  that already applied.
- **patch** is for whole diff blobs and Add/Delete File operations — prefer `edit`/
  `edit_patch` otherwise. Unified-diff `@@` line numbers and context must match the file;
  on "Hunk FAILED" switch to `edit`, don't re-send the diff.

## lsp — language-server code intelligence

Analyze and refactor code through real language servers (no grep). One `lsp` tool, many actions:

| action | needs | returns |
|---|---|---|
| `definition` | target | where a symbol is defined |
| `references` | target | every use of a symbol |
| `hover` | target | type/signature/doc at a position |
| `symbols` | `file_path` (or `symbol`) | document outline (kinds + line ranges) |
| `workspace_symbols` | `query` + (`file_path` or `language`) | project-wide symbol search |
| `rename` | target + `new_name` | a WorkspaceEdit — **`dry_run=true` by default** (diff preview) |
| `diagnostics` | `file_path` (or `symbol`) | compile/lint problems; a server that never answered is reported as such, not as clean |
| `check` | `file_paths=[...]` | **fail-closed edit gate**: PASS/FAIL/NOT_CHECKED/NOT_APPLICABLE per file per context, then `OVERALL` |
| `servers` | `server_action` = list\|status\|start\|stop\|restart | availability + lifecycle |

**Addressing a target** (definition/references/hover/rename): either
- `file_path` + `line` + `column` — **line/column are 1-based** (converted to LSP's 0-based internally), or
- `symbol` (+ optional `project_id`) — resolved via the local code index (`local_code_index action=index` first if missing).

**rename** never writes unless you pass `dry_run=false` (which also requires the `edit` permission); a dry run
renders a per-file diff plus a summary.

**check** — verify every touched file with `lsp action=check file_paths=[...]`. `OVERALL PASS` needs every file to have at
least one PASS and no FAIL/NOT_CHECKED; a file nothing checked FAILS. NOT_CHECKED (TIMEOUT, CHANGED_DURING_CHECK, NO_SERVER,
SERVER_ERROR, BUSY) proves nothing either way. C/C++/CUDA run one clangd per compile database listed in
`<project>/.kompile/lsp-check.json` (`{"compileDatabases":{name:path}, "defaultBackends":[...]}`; else `compile_commands.json`
at the root or `build/`): EXACT = the file's own row, INCLUDER = a header checked through translation units that directly
include it (`max_dependents`, 0 = all), INFERRED = a header nothing includes or a new source not yet in the database
(provisional), NOT_APPLICABLE = that build compiles nothing there. `backend=[...]` makes those databases and a verdict on
each mandatory; `compile_db=["NAME=PATH"]` adds one. nvcc rows are rewritten to clang CUDA flags (clang's frontend, not nvcc
device codegen). `overlay=<dir> overlay_root=<dir>` checks staged files as unsaved buffers without touching the tree. Other
languages use their project server (PROJECT). Syntax/semantic only — no build inclusion, link or runtime proof.

**Languages / servers** — the first installed command in each entry wins; `servers server_action=list` shows which are
installed and how to install the rest: java (jdtls), kotlin (kotlin-lsp | kotlin-language-server), scala (metals), groovy,
clojure, c/c++/cuda/objc (clangd | ccls), rust (rust-analyzer), go (gopls), zig (zls), swift (sourcekit-lsp), fortran (fortls),
c# (csharp-ls | OmniSharp), f# (fsautocomplete), python (pyright | basedpyright | pylsp | jedi-language-server), ruby (ruby-lsp |
solargraph), php (intelephense | phpactor), lua, perl, r, julia, bash, powershell, haskell (hls), ocaml (ocamllsp), elixir,
erlang (elp | erlang_ls), gleam, elm, dart, typescript/javascript (typescript-language-server | vtsls), vue, svelte, astro, html,
css/scss/less, graphql, json, yaml, toml (taplo), xml (lemminx), markdown (marksman), latex (texlab), sql, Dockerfile, terraform,
nix (nil | nixd), cmake (incl. CMakeLists.txt), protobuf. jdtls's first start is slow (it indexes the project).

Override the table per-user in `~/.kompile/lsp-servers.json` (`{"servers":{"<lang>":{ … }}}`; `"enabled":false` disables one;
`"command"` replaces the built-in fallbacks unless `"alternatives"` lists its own; `"filenames"` matches extension-less files).
Server stderr is drained to `~/.kompile/logs/lsp/`.

## Large results & reference handles — do NOT work around these

When a tool's output is large it is **not** returned inline — the full result is cached and you
get a handle instead: `[Full result cached as ref:ID — N chars, M lines]`. **This is normal, not
an error or a failure.** It exists so a big output doesn't flood the context window; the data is
already computed and waiting.

- **READ it** with `fetch_result(result_id="ID", offset=<1-based line>, limit=<lines>)`, paging as
  needed — or `fetch_result(result_id="ID", pattern="<regex>")` to return only the matching lines
  (grep over the cached result) so you pull just what you need. Fetching is cheap.
  Example: after `[Full result cached as ref:9f3a — 900 lines]`, run
  `fetch_result(result_id="9f3a", pattern="error")` for only the error lines, or
  `fetch_result(result_id="9f3a", offset=1, limit=40)` for the first 40.
- **Batch it** when you need more than one slice — several windows of one result, several
  patterns, or several handles: one `fetch_result_batch(requests=[{result_id, offset?, limit?,
  pattern?}, ...])` call instead of sequential `fetch_result` calls.
- **Do NOT** re-run the same tool with different flags, and **do NOT** fall back to `bash`
  (`grep`/`cat`/…), just to dodge the handle. That repeats work already done, burns tokens, and can
  miss data. Re-run the original tool **only** when you genuinely need a different or narrower query.
- Handles expire after ~15 min; only if `fetch_result` reports "expired" should you re-run the tool.
