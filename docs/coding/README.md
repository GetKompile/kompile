# Coding Tools

Kompile gives coding agents three purpose-built layers for understanding, navigating, and verifying a repository — without dumping entire files into context or guessing with brittle `grep` chains:

1. **[Local Code Index](./code-index.md)** (`local_code_index` / `kompile code-index`) — an offline SQLite + FTS5 structural index with background watchers, call graphs, blast-radius analysis, git co-change history, and portable KGraph projection.
2. **[File Context & Notes](./file-context.md)** (`file_context`, `read(include_context=true)`, `file_note`, `file_activity`) — a fast, bounded, read-only dossier for any file combining indexed declarations, structural/KGraph edges, durable per-file notes, and relevant open incidents.
3. **[LSP](./lsp.md)** (`lsp`) — real language-server intelligence (definition, references, call hierarchy, hover, project-wide rename) and a **fail-closed `check` verification gate** across ~45 languages, including multi-backend C/C++/CUDA compile databases.

---

## How the three layers work together

```text
  1. Orient (cheap, broad)
     local_code_index  ──►  find symbols, callers, implementors, impact, debug_trace
            │
            ▼
  2. Inspect one file (bounded, zero file-dump)
     file_context / read(include_context=true)  ──►  notes + declarations + KGraph edges + incidents
            │
            ▼
  3. Navigate & edit with compiler accuracy
     lsp (definition, references, call_hierarchy, hover, rename)  +  edit / edit_batch / edit_patch
            │
            ▼
  4. Verify before running expensive builds (fail-closed)
     lsp action=check file_paths=[...]  ──►  PASS / FAIL / NOT_CHECKED per file & backend
```

Every layer feeds the next:
- **`lsp`** can address targets by **`symbol`** instead of manual line/column coordinates by resolving the symbol through the **local code index**.
- **`file_context`** reads the committed **local code index** (in a non-blocking SQLite WAL transaction) and joins it with the projected **`.kompile/graph.kgraph`**, durable **`file_note`** records, and open **project incidents**.
- **`BackgroundIndexService`** listens directly to Kompile's `edit` and `write` tools (`noteFileWritten`), so incremental index refreshes kick off immediately after an edit and subsequent reads join cleanly without stalling on directory walks.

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
| Stage changes for review or during a build window | `draft` / `draft_batch` | Version-controlled JGit drafts (`.kompile/drafts.git`), 3-way rebase, atomic drift/lock-checked apply & revert |
| Search historical coding-agent edits, unified diffs & draft history | `diff_index` / `/diffs` | Searchable, filterable, sortable `old`/`new`/unified diffs across sessions, agents & `kompile-draft` commits (even for untracked files) |
| Track verified test passes & regressions across commits | `test_milestone` / `/test-milestones` | Automatic harness capture (`source=harness`) across 20+ test runners, anti-spoofing guards, and commit attribution |

## Dive into each tool

- **[Languages & Required Tools](./languages.md)** — what works out of the box vs which language servers need to be installed, root markers, build files (`compile_commands.json`, `pom.xml`, `pyproject.toml`, `tsconfig.json`), and install commands for all 45+ languages.
- **[LSP: Language-Server Intelligence & Edit Gate](./lsp.md)** — all 10 actions, `check` verdicts, C/C++/CUDA compile databases, `overlay` checking, and custom server config.
- **[Local Code Index & Code Graph](./code-index.md)** — SQLite FTS5 + incremental fingerprinting, background watchers, KGraph projection, all MCP actions, and `kompile code-index` CLI.
- **[File Context, Notes & Multi-Agent Activity](./file-context.md)** — how `FileContextService` assembles bounded context, durable `file_note` storage, `read(include_context=true)`, and `file_activity`.
- **[Draft Workflow (`draft` & `draft_batch`)](./draft-workflow.md)** — JGit-backed `.kompile/drafts.git` revisions, 3-way rebase, atomic lock-checked applies, clean reverts, and `DraftEnforcerPolicy`.
- **[Diff Index (`diff_index`)](./diff-index.md)** — Searchable, filterable, sortable edit history mined from coding-agent transcripts and `kompile-draft` commits, plus `/diffs` and `/api/diff-index`.
- **[Automatic Test Milestone Recording](./test-milestones.md)** — zero-config automatic test capture across JVM, JS/TS, Python, Rust, Go, C/C++, and custom runners, anti-spoofing safeguards, `/test-milestones`, and `test_milestone`.
