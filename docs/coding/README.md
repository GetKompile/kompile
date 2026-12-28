# Coding Tools: Control, Review & Ship Faster

In a **24/7 software factory** serving an engineering team across a wide variety of agents, raw shell access and unreviewed edits slow teams down instead of speeding them up. Kompile organizes its coding tools into two complementary layers — **Code Understanding & Navigation** and **Change Tracking & Verification** — so agents explore large codebases cheaply without dumping files into context, stage clean reviewable changes under mechanical control, verify with real language servers and tests, and leave a complete, per-agent audit trail for faster code review. *(See **[24/7 Software Factories](../getting-started/software-factories.md)** for the full team setup.)*

### Code Understanding & Navigation
1. **[Local Code Index](./code-index.md)** (`local_code_index` / `kompile code-index`) — an offline SQLite + FTS5 structural index with background watchers, call graphs, blast-radius analysis, git co-change history, and portable KGraph projection.
2. **[File Context & Notes](./file-context.md)** (`file_context`, `read(include_context=true)`, `file_note`, `file_activity`) — a fast, bounded, read-only dossier for any file combining indexed declarations, structural/KGraph edges, durable per-file notes, and relevant open incidents.
3. **[LSP](./lsp.md)** (`lsp`) — real language-server intelligence (definition, references, call hierarchy, hover, project-wide rename) and a **fail-closed `check` verification gate** across ~45 languages, including multi-backend C/C++/CUDA compile databases.

### Change Tracking & Verification
4. **[Draft Workflow](./draft-workflow.md)** (`draft` / `draft_batch`) — an isolated off-tree staging repository (`.kompile/drafts.git`) for preparing reviewable changes during builds or multi-agent work, with 3-way rebase, atomic drift/lock-checked apply, and clean revert.
5. **[Diff Index](./diff-index.md)** (`diff_index` / `/diffs`) — a searchable, filterable, sortable index of every coding-agent edit and draft revision/apply/revert (including untracked files), attributed to exact session, agent, and model.
6. **[Automatic Test Milestones](./test-milestones.md)** (`test_milestone` / `/test-milestones`) — deterministic harness capture of real test runs stamped with Git `HEAD` and session/subagent origin, with built-in anti-spoofing safeguards.

---

## How the layers work together

```text
  1. Orient (cheap, broad)
     local_code_index  ──►  find symbols, callers, implementors, impact, debug_trace
            │
            ▼
  2. Inspect one file (bounded, zero file-dump)
     file_context / read(include_context=true)  ──►  notes + declarations + KGraph edges + incidents
            │
            ▼
  3. Make or stage changes safely (Change Tracking)
     • Direct edits: edit / edit_batch / edit_patch (read-before-edit + edit_coordinator locks)
     • Staged edits: draft / draft_batch (.kompile/drafts.git ──► show ──► rebase ──► atomic apply/revert)
            │
            ▼
  4. Verify before declaring done (fail-closed)
     lsp action=check file_paths=[...]  +  build / test run (auto-recorded by test_milestone)
            │
            ▼
  5. Audit & trace history anytime (Change Tracking)
     diff_index / /diffs (every edit & draft commit)  +  /test-milestones (verified pass/fail trail)
```

Every layer feeds the next:
- **`lsp`** can address targets by **`symbol`** instead of manual line/column coordinates by resolving the symbol through the **local code index**.
- **`file_context`** reads the committed **local code index** without blocking on active refreshes and joins it with the projected **`.kompile/graph.kgraph`**, durable **`file_note`** records, and open **project incidents**.
- Incremental background indexing listens directly to Kompile's `edit` and `write` tools, so index refreshes kick off immediately after an edit and subsequent reads join cleanly without stalling on directory walks.

---

## Change tracking: how changes are made, staged, and audited

Kompile never treats edits as opaque shell side effects. Every code modification flows through one of two tracked paths — and both feed the same audit trail:

- **Direct working-tree edits (`edit`, `edit_batch`, `edit_patch`, `write`)**:
  - Guarded by the Enforcer's **read-before-edit** rule so replacements match exact current text rather than guessing.
  - Multi-file changes batch in one `read_batch` → `edit_batch` / `edit_patch` pass, with atomic per-file application and `edit_coordinator` file locks when multiple agents share a repository.
  - Every edit is recorded immediately in the session's tool-call journal (visible via `/diffs`) and indexed into **`diff_index`** with its `oldString`, `newString`, unified diff, session, agent, and model.
- **Staged off-tree drafts (`draft` & `draft_batch`)**:
  - When a build is active, a file is locked by another session, or you want to review a diff before touching your working tree, agents stage edits in `<project>/.kompile/drafts.git` instead of ad-hoc temp copies.
  - Drafts support `show` (unified diff), `rebase` (3-way merge against moved live files), atomic `apply` (refuses drift or foreign locks), and clean `revert` — and every `create`, `revise`, `rebase`, `apply`, and `revert` writes an attributed entry (`source=kompile-draft`) into **`diff_index`**.
- **Verification tied to changes (`lsp action=check` & `test_milestone`)**:
  - Touched files (or staged draft overlays) pass fail-closed `lsp action=check` before full builds.
  - When tests run via `build`, `process`, or `bash`, Kompile automatically captures real pass/fail counts alongside the Git `HEAD` revision (`source=harness`), inspectable via `/test-milestones`.

---

## Coding Tools Browser UI (`:8084`)

Install the standalone **Coding Tools** companion (`kompile install coding-tools && kompile web --app coding-tools`) for a dedicated browser review workspace across **Pull Requests**, **GitHub PRs**, **Drafts**, **Diff Index**, **Builds**, **Test Milestones**, **Script Runs**, **File Context**, **Git History**, and **Code Explorer**:

![Kompile Coding Tools Pull Requests and Conversation Reviews](/images/sub-apps/coding-tools-reviews.png)

*Pull Requests & Conversation Reviews (`/#/reviews`): filter agent-attributed diffs and version-controlled drafts by project, agent, source, model, or approval status.*

![Kompile Coding Tools Code Explorer and Impact Analysis](/images/sub-apps/coding-tools-code-explorer.png)

*Code Explorer & Impact Analysis: query the offline SQLite + FTS5 structural code index for symbols, outlines, and reverse-dependency blast radius.*

![Kompile Coding Tools Test Milestones](/images/sub-apps/coding-tools-test-milestones.png)

*Test Milestones: track automatic pass/fail test runs across projects, modules, commits, and agent conversations (`Flat`, `By Module`, `By Conversation`, `By Outcome`, `By Project`, and `Transcript Context`).*

---

## When to use which tool

| Need | Best Tool | Why |
|---|---|---|
| Locate a class, function, or concept across a repo | `local_code_index` (`ranked_search`, `blended_search`, `spath`) | Multi-signal ranking + graph boost, offline SQLite FTS5 |
| Understand a file's public surface before opening it | `file_context` or `local_code_index action=signatures` | Bounded summary (70–95% fewer tokens than reading raw files) |
| Trace a bug from symptom to blast radius in one call | `local_code_index action=debug_trace` | Combines search + callers + trace + impact in one step |
| Check uncommitted changes and what they affect | `local_code_index action=changed_context` | Git-aware entity + impact analysis |
| Jump to exact resolved definition or all typed references | `lsp` (`definition`, `references`, `call_hierarchy`) | Compiler/type-checker precision (resolves overloads & imports) |
| Rename a symbol safely across a codebase | `lsp action=rename` (`dry_run=true` first) | Semantic `WorkspaceEdit` with diff preview before writing |
| Verify edits compile/type-check before running full builds | `lsp action=check` | Fail-closed multi-file gate (incl. multi-DB `clangd` & `overlay`) |
| Leave a durable warning/rationale pinned to a file | `file_note action=add` | Survives code reindexing & KGraph replacement; surfaced by `file_context` |
| Search literal strings, config keys, or non-code files | `grep` / `grep_batch` | Fast exact/regex text search where AST/LSP doesn't apply |
| Coordinate edits across parallel subagents | `file_activity` + `edit_coordinator` | Tracks reads/writes, change notifications, and file locks |
| Stage changes for review or during a build window | `draft` / `draft_batch` | Version-controlled isolated drafts (`.kompile/drafts.git`), 3-way rebase, atomic drift/lock-checked apply & revert |
| Search historical coding-agent edits, unified diffs & draft history | `diff_index` / `/diffs` | Searchable, filterable, sortable `old`/`new`/unified diffs across sessions, agents & `kompile-draft` commits (even for untracked files) |
| Track verified test passes & regressions across commits | `test_milestone` / `/test-milestones` | Automatic harness capture (`source=harness`) across 20+ test runners, anti-spoofing guards, and commit attribution |

## Dive into each tool

- **[Languages & Required Tools](./languages.md)** — what works out of the box vs which language servers need to be installed, root markers, build files (`compile_commands.json`, `pom.xml`, `pyproject.toml`, `tsconfig.json`), and install commands for all 45+ languages.
- **[LSP: Language-Server Intelligence & Edit Gate](./lsp.md)** — all 10 actions, `check` verdicts, C/C++/CUDA compile databases, `overlay` checking, and custom server config.
- **[Local Code Index & Code Graph](./code-index.md)** — SQLite FTS5 + incremental fingerprinting, background watchers, KGraph projection, all MCP actions, and `kompile code-index` CLI.
- **[File Context, Notes & Multi-Agent Activity](./file-context.md)** — how bounded per-file context dossiers, durable `file_note` storage, `read(include_context=true)`, and `file_activity` work together.
- **[Draft Workflow (`draft` & `draft_batch`)](./draft-workflow.md)** — isolated `.kompile/drafts.git` revisions, 3-way rebase, atomic lock-checked applies, clean reverts, and draft enforcer rules.
- **[Diff Index (`diff_index`)](./diff-index.md)** — Searchable, filterable, sortable edit history mined from coding-agent transcripts and `kompile-draft` commits, plus `/diffs`.
- **[Automatic Test Milestone Recording](./test-milestones.md)** — zero-config automatic test capture across JVM, JS/TS, Python, Rust, Go, C/C++, and custom runners, anti-spoofing safeguards, `/test-milestones`, and `test_milestone`.
