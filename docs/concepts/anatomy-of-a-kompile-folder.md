# Anatomy of a `.kompile` Folder

Kompile stores all harness state on plain files inside **two** `.kompile` folders — no hidden central database, no opaque cloud state, and no surprises about what stays local versus what can be shared across machines.

```mermaid
flowchart TB
    HOME["~/.kompile/\n(Personal Kompile Home)\nBinaries • Auth • Conversations\nGlobal Memory, Skills, Roles & Config\nPeer Identity • Logs • Caches"]
    PROJ["&lt;project&gt;/.kompile/\n(Per-Repository Project Folder)\nProject Memory • Enforcer & Hooks\nResource Policy • LSP Compile DBs\nDrafts • Milestones • Locks • Logs"]
    SESSION["Active Session\n(CLI flags / env vars / live chat)"]

    HOME -->|"Inherited defaults"| PROJ
    PROJ -->|"Project overrides"| SESSION
```

**Configuration precedence:** CLI flags & environment variables → active session → **project (`<project>/.kompile/`)** → **user home (`~/.kompile/`)** → built-in defaults.

---

## 1. Inside `~/.kompile/` (Your Personal Kompile Home)

Created when you install Kompile or launch your first session, `~/.kompile/` (`%USERPROFILE%\.kompile` on Windows) holds your installed runtime, global defaults, conversation archive, and machine-local credentials.

### Installed distribution & companion overlays

| Path | What it holds | How it is managed |
|---|---|---|
| `bin/` | `kompile` launcher (or native binary) and companion launcher scripts (`kompile-chat`, `kompile-coding-tools`, `kompile-contextual-intelligence`, etc.) | [Installation & Updates](../getting-started/installation.md), `kompile update` |
| `lib/` | Core harness JARs and installed companion overlays (`kompile-chat-harness.jar`, `kompile-local-runtime.jar`, etc.) | `kompile list`, `kompile install <component>`, `kompile uninstall <component>` |
| `components/` | Versioned component jars resolved by `ComponentRegistry` | `kompile install`, `kompile update` |
| `extensions/` | Installed CLI extensions / plugins (`/extension`) | `/extension`, `kompile sources install`, peer artifact sync (`plugins`) |
| `.dist-info.json`, `manifest.sha256`, `.local-runtime-info.json` | Distribution lane metadata, SHA-256 verification manifest, and active `local-runtime` backend record | Written by `install.sh` / `install.ps1` / `kompile update` |

### Portable user knowledge & defaults (sync-safe)

| Path | What it holds | Sync family |
|---|---|---|
| `memory/` | Global `MEMORY.md` and typed memories (`user`, `feedback`, `project`, `reference`) | `memories` |
| `skills/` | User-scoped reusable skills (`SKILL.md` bundles) | `skills` |
| `provider-skills/` | Provider-specific synced skill bundles | `provider-skills` |
| `roles/` | Custom subagent roles & tool allowlists (`role_manager`) | `roles` |
| `system-prompts/` | Reusable prompt templates | `prompts` |
| `agents/` | Custom agent definitions | `agents` |
| `config/` | Shared JSON policies (`sources.json`, `subagent-config.json`, `gc-config.json`, `update.json`, `mcp-servers.json`, `tool-gateway-config.json`, `model-prices.json`, `resume.json`, etc.) | `config` *(excluding machine-bound & secret files)* |
| `chat-config.json`, `chat-profiles.json`, `harness-config.json`, `hooks.json`, `process-limits.json`, `resource-policy.json`, `lsp-servers.json`, `chat-workspace.json` | User-level chat defaults, guardrails, hooks, process/resource policies, LSP overrides, and Web Harness registered project roots | `cli-settings` *(opt-in)* or edited via `kompile configure` / Web Harness |

### Conversations, transcripts & tool-call records

| Path | What it holds | Managed by |
|---|---|---|
| `conversations/<id>.txt`, `<id>.ledger.jsonl`, `<id>.metrics.json`, `<id>.todos.json`, `<id>.progress.jsonl` | Transcripts, structured conversation ledgers, token/cost metrics, task lists, and `/progress-reports` | `/resume`, `kompile gc` (`/gc`), Web Harness **`/#/storage`** & **`/#/insights`** |
| `conversations/tool-calls/` | Per-session & cross-session tool-call journals (`all-tool-calls.jsonl`, `tool-usage.jsonl`, gzipped invocation payloads) | `tool_call_catalog`, `/gc purge` (compacts retired journals) |
| `conversations/<id>/tmp/`, `<id>/result-cache/` | Per-session scratch space and cached large-result handles (`ref:ID` / `fetch_result`) | `/gc` (`session-tmp`, follows owning session) |
| `conversations/.search-index.db`, `.trash/` | SQLite FTS transcript search index and reversible SHA-256-verified conversation archives | `/gc chats`, `/gc pin`, `/gc restore` |

### Machine identity, credentials & hardware state (never passively synced)

| Path | What it holds | Protection |
|---|---|---|
| `auth.json` | Stored provider API keys, OAuth tokens, and blob-store secrets | `0600` owner-only, no-follow I/O; hard-excluded from unified sources |
| `peer/identity/` | Pinned TLS certificate (`identity.p12`), password, and bearer token | `0600` / `0700` owner-only; never synced or broadcast |
| `config/nd4j-environment-config.json`, `subprocess-backend-config.json`, `gpu-limits.json`, `hardware-profile.json`, `local-serving.json` | Machine-specific GPU, ND4J/DSP diagnostics, and backend jar resolution config | Excluded from portable sync so one machine's GPU layout never breaks another |

### Runtime logs, active sessions & caches

| Path | What it holds | Managed by |
|---|---|---|
| `logs/` | `cli/` probe & harness logs, `llm-failures/` error artifacts, `subprocesses/<id>.log` (including nested `model-serving/`), `transcripts/`, `lsp/` | `log-retention.json`, `/process-logs`, Web Harness **`/#/logs`** |
| `process-output/` | Global background command logs (`proc-NNN.log`) | `/gc` (`process-output`, 7-day idle TTL) |
| `instances/`, `sessions/`, `queues/`, `run/`, `web-session-state/` | Live JVM instance registrations (`HarnessInstanceRegistrar`), active session locks, queued messages, staged web attachments | Cleaned automatically / `/gc` (`aux-state`, `temp`) |
| `cache/`, `tmp/`, `truncated-outputs/`, `memory-backups/` | DSP plan disk cache (`cache/dsp/`), CDS startup archive (`cache/cds/`), update-check cache, spillover tool outputs, memory snapshots | `/gc` (`temp`, `session-tmp`, `aux-state`), Web Harness **`/#/storage`** |

---

## 2. Inside `<project>/.kompile/` (Per-Repository Project Folder)

Any repository or directory becomes a Kompile project automatically the moment you run `kompile chat`, `kompile chat --web`, or `kompile mcp-stdio` inside it. Kompile creates `<project>/.kompile/` to isolate that repository's memory, rules, drafts, and execution artifacts from every other project.

### Project rules, guardrails & knowledge

| Path | What it scopes to this repository |
|---|---|
| `memory/` | Project `MEMORY.md` and typed project memories (`user`, `feedback`, `project`, `reference`) |
| `enforcer-config.json`, `enforcer-diff-patterns.json`, `enforcer/` | Pre-tool Enforcer & Judge rules, workflow mode (`off`/`advisory`/`enforced`), and archived turn diffs for `/archive` & `/rollback` |
| `hooks.json` | Project-scoped pre/post tool command hooks (`/hooks`) |
| `resource-policy.json`, `resource-monitor.json` | Project `low`/`high` command admission lanes (`/resources`) and CPU/RAM/GPU pressure thresholds (`/resource-monitor`) |
| `lsp-check.json` | Project C/C++/CUDA `compileDatabases` and `defaultBackends` for fail-closed `lsp action=check` |
| `chat-config.json`, `chat-profiles.json`, `chat-workflows.json`, `chat-reminders.json`, `chat-continue.json`, `agent-defaults.json` | Project default provider/model, named profiles, multi-model workflows, standing reminders, auto-continue triggers, and per-agent defaults |
| `skills/`, `roles/`, `scripts/`, `incidents/` | Repo-specific skills, subagent roles, registered scripts (`script_manager`), and recorded incidents (`incident`) |

### Coding, review & live multi-agent execution state

| Path | What it holds |
|---|---|
| `drafts.git/` | Isolated bare git store for staged `draft` edits and atomic apply/revert (keeps your working tree clean during review) |
| `test-milestones/` | Project-scoped test run milestones (`/test-milestones`, auto-captured and agent-recorded) |
| `build-provenance/` | Recorded build invocations and commit provenance (`build` / `build_provenance`) |
| `coordination/` | Multi-agent file edit locks and message-bus state (`edit_coordinator`) |
| `task-registry/`, `task-results/` | Subagent task trees and delegated task outputs |
| `process-output/`, `script-runs/`, `logs/` | Per-session background command logs (`proc-NNN.log`), script run output, and project runtime logs |
| `sessions/`, `agent-state/`, `state/`, `cache/`, `tmp/`, `memory-backups/` | Active project session state, local code index cache, scratch files, and memory compaction backups |

*Beside `<project>/.kompile/`, a repository may also contain `AGENTS.md` (standing instructions), `.mcp.json` (project MCP servers), an optional `kompile.project.json` manifest (`kompile project init`), and `data/crawls/` (folder-local RAG / `.kgraph` knowledge bases when `local-runtime` is installed). See **[Projects](../getting-started/projects.md)**.*

> [!TIP]
> **What belongs in `.gitignore`?**
> Most teams ignore transient runtime folders (`process-output/`, `coordination/`, `drafts.git/`, `logs/`, `cache/`, `tmp/`, `sessions/`, `task-registry/`, `task-results/`, `script-runs/`, `memory-backups/`, `*.lock`) while optionally committing shared team policy files (`enforcer-config.json`, `resource-policy.json`, `hooks.json`, `lsp-check.json`, `skills/`, `roles/`).

---

## 3. How a `.kompile` Folder Is Managed

Everything inside `~/.kompile/` and `<project>/.kompile/` is managed through **shared, lock-safe services** used identically by the CLI, MCP tools, and Web Harness:

1. **Zero-ceremony creation & atomic updates**: Directories are created lazily on first use. Shared registries (`chat-workspace.json`, `sources.json`, `hooks.json`, `subagent-config.json`) use cross-process file locks and atomic write-and-replace so concurrent terminals and browser panes never corrupt state.
2. **Fail-closed secret hygiene**: `auth.json` and `peer/identity/*` enforce POSIX `0600`/`0700` owner-only permissions with no-follow file I/O and refuse symlinks.
3. **Inspection without guessing**: Run `kompile explain` (or `/explain` in chat) for a zero-secret inventory of every installed component, config layer, peer, and source; run `kompile doctor` to validate paths and backends; run `kompile list` to view installed companion overlays.
4. **Dry-run-first storage & log cleanup**: `kompile gc` (`/gc`) and the Web Harness **`/#/storage`** tab share `GcService` and `ManagedCacheCatalog`. Every cleanup defaults to a dry-run report, archives old conversations reversibly into `.trash/` with SHA-256 manifests (never permanently deleting chats unless you explicitly pass `trash --delete-conversations --yes`), and lets you pin or restore sessions anytime.
5. **Unified log discovery**: `ProcessLogBrowser` indexes logs across both `.kompile` roots (`project-process`, `global-process`, `runtime`, `subprocess`, `transcript`, `lsp`) for `/process-logs` and the Web Harness **`/#/logs`** tab — including chunked complete raw downloads.

---

## 4. What Can Be Synced — and What Is Never Synced

Kompile distinguishes **portable knowledge & configuration** from **sensitive credentials**, **explicit runtime binaries**, and **machine-local runtime state** (enforced in `SyncCatalog` and `HarnessComponent`):

### Syncable component families

| Tier | Preset / Family | What moves | Where it works |
|---|---|---|---|
| **Default portable** | `default` (`skills`, `memories`, `roles`) | Reusable skills, persistent memories, and subagent roles | `kompile peer sync`, `kompile sources` (peers, S3/R2/HTTP/FS blob stores, local dirs), Web **`/#/sources`** |
| **Extended portable** | `portable` (adds `prompts`, `provider-skills`, `agents`, `config`, `extensions`) | System prompt templates, provider skills, custom agents, non-secret config files, and CLI extensions | `kompile peer sync --only portable`, `kompile sources`, Web **`/#/sources`** |
| **Transcripts & audit history** | `transcripts`, `judge-records` *(part of `cli-state`)* | Conversation transcripts and judge audit records | `transcripts` works on both `kompile peer sync` and unified `kompile sources` / blob stores (sidecar `.tmp`/`.idx` files excluded); `judge-records` via `kompile peer sync` |
| **Opt-in sensitive state** | `cli-settings`, `credentials`, `harness-settings`, `harness-credentials` *(presets `cli-state`, `harnesses`)* | Kompile CLI settings/credentials and external Codex/Claude/Gemini/OpenCode/Qwen/Pi/Agy settings & login files | **Explicit opt-in only** via `kompile peer sync --only ... --apply --yes` between trusted pinned-TLS peers (never exposed on unified `kompile sources` or blob stores) |
| **Runtime & companion binaries** | `--artifacts` (`harness`, `cli-all`, `runtime`, `contextual-intelligence`, `local-runtime`, `serving`, `backend-libs`, `plugins`) | Slim harness launchers/JARs, plugins, or backend-coupled local-runtime overlays | `kompile sync <peer> --artifacts ...` (`--allow-artifacts` required on listener) and Web **`/#/sources`** (**Backends & Plugins**) |

> [!NOTE]
> **Dry-run by default & safe sync rules:** `kompile peer sync` previews every diff before writing (`--apply --yes` required to mutate), never deletes files unless `--allow-delete` is enabled on **both** peers, and caps individual synced files at 16 MiB. When syncing across scopes, global scope roots at `~/.kompile/` and project scope roots at `<project>/.kompile/`.

### Never synced as portable state

Even if you pass `--only all`, Kompile's sync and unified-source layers **never** copy machine-bound state, live locks, or local caches across hosts:

- **Secrets & peer identity on unified sources (`HarnessComponent`)**: `auth.json`, `credentials.json`, `peer-identity.json` are hard-blocked from `kompile sources`, blob stores, and external source search/sync.
- **Hardware & GPU profiles**: `nd4j-environment-config.json`, `subprocess-backend-config.json`, `gpu-limits.json`, `hardware-profile.json`, `local-serving.json`, `instance-registry.json`.
- **Live runtime, locks & scratch**: `instances/`, `sessions/`, `run/`, `daemon/`, `coordination/`, `queues/`, `tmp/`, `web-session-state/`, `*.lock`.
- **Caches, local indices & build/review stores**: `cache/`, `llm-cache/`, `index/`, `indices/`, `memory-index/`, `.search-index.db`, `drafts.git/`, `test-milestones/`, `truncated-outputs/`.
- **Logs & process output**: `logs/`, `process-output/` are never blindly synced — instead, paired machines can **browse, search, grep, and download peer logs read-only over mutual TLS** via `kompile peer logs` or the Web Harness **`/#/logs`** tab (listeners can opt out with `--no-logs`).

---

## 5. Managing & Syncing Across Peers and Components: CLI ↔ Web Harness Map

Every `.kompile` folder task has matching CLI commands, MCP tools, and Web Harness pages that read and write the exact same underlying files:

| What you want to do | CLI / Slash Command / MCP Tool | Web Harness Page (`kompile chat --web`) | Deep-Dive Guide |
|---|---|---|---|
| **Discover, search, pull, push & offload across peers, blob stores & external harnesses** | `kompile sources`, `/sources`, `sources` MCP, `/blob-store`, `blob_store` MCP | **`/#/sources`** (*Sources* & *Peers & Stores* panels) | [Peers & Sources](./peers-and-sources.md) · [Peer Walkthroughs](../getting-started/peer-walkthroughs.md) |
| **Pair encrypted TLS peers, sync state & push runtime artifacts** | `kompile peer`, `kompile sync`, `peer` MCP | **`/#/sources`** (*Peers & Stores*, *Backends & Plugins*) | [CLI Peer Sync Reference](../cli-peer-sync.md) |
| **Guided machine-to-machine migration** | `kompile migrate`, `/migrate` | **`/#/chat`** (`/migrate`) | [Peers & Sources](./peers-and-sources.md) |
| **Sync external Codex / Claude / Gemini / OpenCode / Agy settings & transcripts** | `kompile peer sync --only harnesses`, `kompile resume`, `resume` MCP | **`/#/chat`** (bidirectional native session browser) & **`/#/sources`** | [Harness Sync](../cli-harness-sync.md) · [Import & Resume](./import-and-resume.md) |
| **Install, list, update, or remove companion overlays & manage local/peer models** | `kompile list`, `kompile install`, `kompile update`, `kompile uninstall`, `kompile local-models` | **`/#/sources`** (*Local & Peer Models* sizing, diagnostics, stale **Restart**) & top-bar **Start** pills | [Modular Companion Apps](../getting-started/companion-modules.md) · [Local Models](../local-models/README.md) |
| **Audit disk usage, archive/pin/restore sessions & edit GC policies** | `kompile gc`, `/gc`, `gc` MCP | **`/#/storage`** (per-home & per-project breakdown, interactive browser, `gc-config.json` editor) | [Disk Space, Storage & GC](./gc-and-storage.md) |
| **Browse, search & download local and remote mTLS peer logs** | `/process-logs`, `kompile peer logs` / `log`, `peer` MCP (`logs`, `log`) | **`/#/logs`** (local + peer selector, chunked raw download) & **`/#/processes`** | [The Web Harness](./web-harness.md) |
| **Manage workspace connectors (Obsidian/NoteSync, Notion, ERP) & messaging channels** | `kompile auth source`, `/integrations`, `integrations` MCP, `kompile auth channel`, `channel` MCP | **`/#/integrations`** & **`/#/channels`** | [Integrations](./integrations.md) · [Channels](./channels.md) |
| **Inspect & edit project config, guardrails, hooks, skills & auth** | `kompile explain`, `kompile configure`, `/enforcer`, `/hooks`, `/resources`, `/subagent-config`, `project_config` & `skill_manager` MCP | **`/#/chat`** (settings gear dialog) & **`/#/settings`** (*Connections*) | [Configuration Reference](../configuration/README.md) · [Projects](../getting-started/projects.md) |

---

## Related guides

- **[Projects](../getting-started/projects.md)** — Zero-ceremony `.kompile/` repos vs. `kompile.project.json` manifests
- **[Configuration Reference](../configuration/README.md)** — Complete file-by-file schema reference for `~/.kompile/` and `<project>/.kompile/`
- **[Disk Space, Storage & GC (`/gc`)](./gc-and-storage.md)** — Retention defaults, reversible `.trash/` archiving, and `/#/storage`
- **[Peers & Sources](./peers-and-sources.md)** — Federated search, pinned-TLS peers, blob stores, and `/#/sources`
- **[The Web Harness](./web-harness.md)** — Full tour of `/chat`, `/insights`, `/processes`, `/logs`, `/sources`, `/integrations`, `/channels`, `/storage`, and `/settings`
- **[Security & Permission Model](./security-and-permissions.md)** — Secret hygiene, `0600` owner-only storage, and pinned-TLS peer boundaries
