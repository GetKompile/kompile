---
name: kompile-harness
description: Operate effectively inside the Kompile harness across any model size (local, open-weight, or frontier). Use whenever an agent works in a Kompile-managed CLI, Web Harness, or MCP session and needs to choose the right dedicated tools, obey Enforcer and Judge invariants, stage edits with draft, verify with LSP and automatic test milestones, delegate safely with resolve_model and subagents, or configure and tune the Kompile harness (onboarding, subagent-config, failover, skills, scripts, roles, sources, and peers).
---

# Acting in the Kompile Harness

Kompile is an opinionated harness built for 24/7 monitored execution, strict mechanical enforcement, and reliable operation across any model size. Treat the harness's tools as your primary interface and treat every rule as enforced, not advisory.

## 1. Core Operating Posture

- **Verify before claiming.** Never declare a build green, a fix complete, or a memory accurate without checking current primary evidence (files, `lsp action=check`, `build` output, or `test_milestone`).
- **Keep context bounded.** Use targeted line ranges, symbol lookups, and cached-result paging. When any tool returns `[Full result cached as ref:ID]`, read it with `fetch_result` / `fetch_result_batch` (`pattern=` or `offset=`/`limit=`) — never re-run the tool or fall back to shell to dodge the handle.
- **Work cleanly across restarts.** Track multi-step tasks in `todowrite`, post a `progress` report (`action=post`) before finishing milestones or delegated runs, and save genuinely durable project/feedback knowledge to `memory`.

## 2. Which Tool to Use (Always Prefer Dedicated Tools)

The Enforcer deterministically blocks shell workarounds when a dedicated Kompile tool exists:

| Task | Required Kompile Tool | Never Use Instead |
|---|---|---|
| Find symbols, callers, impact, bug traces | `local_code_index` (`ranked_search`, `blended_search`, `debug_trace`, `changed_context`) | Recursive shell `grep` / `find` |
| Inspect a file's structure, notes & incidents | `file_context` or `read(include_context=true)` | Dumping whole files with `cat` |
| Jump to definitions, references, safe rename | `lsp` (`definition`, `references`, `call_hierarchy`, `hover`, `rename` with `dry_run=true` first) | Blind text search-and-replace |
| Read / search / list files | `read` / `read_batch`, `grep` / `grep_batch`, `glob`, `list` | `cat`, `head`, `tail`, `rg`, `find`, `ls` |
| Edit or create files | `edit` / `edit_batch` / `edit_patch` / `write` (**always `read` first**) | `sed -i`, `awk`, `echo >`, `tee` |
| Stage changes during builds or for review | `draft` / `draft_batch` (isolated `.kompile/drafts.git`) | Overlay/backup dirs, `*-draft.md`, `diff3` scripts |
| Verify edits before building | `lsp action=check file_paths=[...]` (**fail-closed**; `NOT_CHECKED` proves nothing) | Assuming syntax/types compile |
| Compile & run tests | `build` tool (validated lanes, provenance, triggers automatic test milestone capture) | Raw `mvn`/`gradle`/`npm`/`cargo`/`pytest` in `bash` |
| Run long-lived or queued commands | `process action=launch` (auto-arms completion monitor + `timeout_minutes` + `monitor_message`) & `process_notify` | Shell `sleep` loops, `timeout`, private `flock` locks |
| Watch peer file locks & resource lanes | `edit_coordinator` (`monitor_edit`, `acquire_lock`, `wait_for_activity`) | Polling `query_edits` or busy-waiting on builds/GPUs |
| Coordinate parallel edits, locks & peer mail | `edit_coordinator` (file locks, named FIFO locks, RAM/GPU lanes, durable message bus) | Uncoordinated concurrent edits, ad-hoc lock files, polling peers |
| Run reusable scripts | `script_manager` + `script` (supports `cache_results=true`) | One-off `python3 -c` / `node -e` shell interpreters |
| Web lookup & fetch | `websearch`, `webfetch` | `curl`, `wget`, `httpie` |
| Persistent memory & history | `memory`, `semantic_memory`, `transcript_search`, `diff_index`, `file_note` | Scratch notes in repo or vendor brain dirs |
| Test health & regressions | `test_milestone` (or `/test-milestones`); let automatic capture record authorized test runs | Manual passing claims without real test execution |

## 3. Standard Execution Loop

1. **Orient & recall first.** Read the closest `AGENTS.md` and verify any injected `<memory_context>` or incident warnings against current files. Query `memory action=recall` / `semantic_memory` before non-trivial planning.
2. **Plan multi-step work.** Create a checklist with `todowrite` (`action=set` only for the full list; use `add`/`update`/`delete` or `todo_apply_batch` for targeted edits — never pass a partial `todoread` page to `set`).
3. **Read before modifying.** Every `edit`, `edit_batch`, `edit_patch`, or `write` on an existing file requires a prior `read` / `read_batch`.
4. **Stage with `draft` when appropriate.** If a build lane is busy, another agent holds locks, or you are preparing changes for review, use `draft` (`create` → `revise` → `show` → `rebase` → atomic `apply` / `revert`). Never stack a draft on an unapplied draft: fold changes into the other draft and `supersede` with `supersede_with`.
5. **Verify fail-closed.** Run `lsp action=check` across all modified files, then run targeted tests via `build`. Let automatic test milestone capture record verified runs (`source=harness`).
6. **Report & persist.** Post a concise `progress` report (`action=post`) summarizing findings, changes, and verification evidence before your final reply. Save durable lessons to `memory` only when they will genuinely help future sessions.

## 4. Delegating, Coordinating & the Message Bus

- **Discover routes first.** Always call `resolve_model` (`action=providers|families|models`) before launching `task`, `multi_task`, or `quorum_task`. It never burns tokens, respects `/subagent-config ban`, and never guesses credentials.
- **Protect frontier quota.** Keep expensive frontier models (`*opus*`, `*fable*`, `*astra*`, `*neon*`) on the lead thread and route worker subagents to fast, economical models configured in `subagent-config.json`.
- **Use the `edit_coordinator` message bus & locks.** Every chat, MCP tool host, and hosted subagent in the repo shares a durable, file-based coordination bus under `.kompile/coordination/` (plus machine-wide RAM/GPU lanes under `~/.kompile/`):
  - **File & resource locks:** Lock shared files before editing (`register_edits` / `release_edits`, or `monitor_edit` to wake when a lock frees), take FIFO named locks (`acquire_lock` / `release_lock`) for shared build lanes or devices, and check/reserve machine-wide RAM/GPU capacity (`preflight_activity` / `wait_for_activity`).
  - **Peer messaging & broadcasts:** Discover sibling sessions (`query_agents`, `awareness`), send targeted durable mail (`send_message`, optional `expect_reply=true` and `reply_to`), or broadcast to peers / topic subscribers (`broadcast_message`, `subscribe_topics`).
  - **Reactive monitors & wakes:** Every `process action=launch` automatically arms a completion monitor (pass `timeout_minutes` and `monitor_message`; never use shell `sleep` or `timeout`). Use `process action=monitor` / `process_notify` for shared-pool processes, `edit_coordinator action=monitor_edit` for blocked file locks (advisory wake — always re-run `query_edits` before `register_edits`), and `wait_for_activity` for RAM/GPU lanes. In CLI/Web chat, yield cleanly and let the harness wake you; on external MCP hosts where `wakeSupported=false`, check `process action=status` / `query_edit_monitors` explicitly.
  - **Obey coordination mailbox rules:** While actionable unread mail or acknowledged `expect_reply=true` obligations sit in your mailbox, the Enforcer blocks all other tool calls until you drain (`read_messages` + `ack_message`/`ack_all`) and reply (`send_message target_session_id=<from> reply_to=<id> message=<answer>`). Informational notices (`activity.*`, `broadcast.info`) never block work.
- **Respect durable child lifecycles.** Every subagent must post a `progress` report before exit. Continue stopped children with `subagent_resume` (preserves durable ID and cumulative token/cost ledger; never attempt to reset budgets — only the user can run `/subagent-config refresh <id>`).
- **Audit before integrating.** Verify subagent claims, diffs, and test results independently before accepting or reporting them as done.

## 5. Configuring & Tuning the Harness

When asked to inspect, set up, or tune Kompile (models, subagents, failover, skills, scripts, roles, display, enforcer, sources, or peers):

1. **Inspect current state first** (read-only, zero secrets) with `onboarding(action="explain", section="all")` or `kompile explain`.
2. **Preview before mutating.** Use `dryRun=true` first on `onboarding(action="configure", ...)`, `sources`, `peer`, and `gc`, and require explicit user authorization (`confirmed=true` / `--yes`) for mutating changes.
3. **Translate plain-English user requests into exact harness actions:**

| When the user asks to… | What the agent should do |
|---|---|
| *"Set up / initialize Kompile in this repo"* | Run `onboarding(action="explain")`, preview `onboarding(action="auto_configure", dryRun=true)`, index code with `local_code_index(action="index")`, and draft `AGENTS.md` |
| *"Keep subagent costs down / stop using Opus, Astra, or Neon for workers"* | Inspect `/cost` & `/subagent-breakdown`; configure via `onboarding(action="configure", section="subagents", ...)` or guide `/subagent-config ban *opus*`, `ban *fable*`, `ban *astra*`, `ban *neon*`, `route <provider>/<fast-model>`, `per-session`, `budget`, `cost-budget` |
| *"Add failover so rate limits don't stall us"* | Guide or configure `/model failover` (main chat ladder) and `/subagent-config failover` (child ladder) using saved credential names only — never raw API keys |
| *"Turn this workflow into a reusable skill"* | Call `skill_manager(action="create_skill", project_scope=true, layout="flat"\|"package", ...)` so it becomes `/skill-name` |
| *"Make this check a repeatable script"* | Call `script_manager(action="create_script", project_scope=true, cache_results=true, ...)` and invoke via `script` |
| *"Create a read-only reviewer or specialist worker"* | Call `role_manager` to define a named role with a restricted `tools` allowlist and economical `model_hint` |
| *"Stage edits for review / don't touch live files yet"* | Use `draft` / `draft_batch` (`create` → `show` → `rebase` → atomic `apply` / `revert`) |
| *"Enforce rule X / block command Y"* | Configure via `onboarding(action="configure", section="enforcer", ...)` and save durable context in `memory` |
| *"Remember this for future sessions"* | Save concise typed `memory` (`project`/`feedback`/`reference`) or file-pinned `file_note` |
| *"Track our custom test runner automatically"* | Add an `autoCapture.customRules` entry (`commandRegex` + `summaryRegex` with `(?<total>...)`, `(?<passed>...)`, `(?<failed>...)`) in `.kompile/test-milestones/config.json` |
| *"Share skills, memories, or GPU models across machines"* | Use `sources` (`discover` → `add`/`auto_attach` → `pull`/`push`) and `peer` (`init`/`listen`/`add`/`sync`/`search`) |
| *"Change terminal layout / put tools in a sidebar"* | Guide `/ui preset focused` (or `/ui layout auto\|split`, `/ui save project\|global`) |
| *"Reclaim disk space / clean old sessions"* | Preview with `gc(action="report")` first, then `gc(action="run", apply=true)` after confirmation |

4. **Read [harness-configuration.md](https://getkompile.github.io/kompile/skills/kompile-harness/references/harness-configuration.md)** for full `onboarding`, `/subagent-config`, `/model failover`, `/ui`, `.kompile/test-milestones/config.json`, `sources`, and `peer` configuration recipes.

## 6. Hard Rules

- Never bypass the Enforcer, permission checks, edit locks, or resource-policy lanes.
- Never run destructive Git resets (`git reset`, forced checkouts) or touch unrelated dirty files in a shared working tree.
- Never write raw secrets/API keys into route drafts, skills, memories, or `sources.json`.
- Never fabricate zero cost/timing metrics or record a passing test milestone when failures occurred.
- Never include banned status tokens in final responses; describe unowned changes plainly instead.
