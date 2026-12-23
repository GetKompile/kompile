# Configuration Reference

Kompile separates **user-level** configuration under `~/.kompile/` (and `~/.kompile/config/`) from **project-scoped** overrides under `<project>/.kompile/` and `<project>/.mcp.json` (see **[Anatomy of a `.kompile` Folder](../concepts/anatomy-of-a-kompile-folder.md)** for the full directory layout and peer-sync boundaries). CLI wizards, `/` slash commands, the browser UI, and the `onboarding` MCP tool all read and write these same configuration files.

**Precedence rule:** CLI flags / environment variables → per-session snapshot (where supported) → project config (`<project>/.kompile/` or `<project>/config/`) → user config (`~/.kompile/` or `~/.kompile/config/`) → built-in defaults.

## Interactive CLI Wizards

Running bare `kompile configure` opens a unified numbered menu covering every subsystem, or invoke any wizard directly:

```bash
kompile onboard                  # First-run: detect/install harnesses, auth, import chats, peers
kompile explain [section]        # Inspect everything installed and configured
kompile configure --status       # Print configuration summary and exit
kompile configure init           # Initialize ~/.kompile/ and project .kompile/ defaults
kompile configure app            # Workspace & pipeline wizard (search index, embeddings, flags)
kompile configure chat           # Chat session mode, provider, model, and agent defaults
kompile configure ui             # Chat display layout, sidebar, and inline content routing
kompile configure passthrough    # Inspect external harnesses and MCP tool injection setup
kompile configure enforcer       # Per-project policy rules, banned commands, judge mode, semantic rules
kompile configure judge          # Judge backend, direction checks, and quality scoring
kompile configure code-index     # Configure and index repositories for local code search
kompile configure mcp            # MCP profile, schema level, and custom MCP servers
kompile configure gateway        # Tool gateway evaluation rules
kompile configure agent-defaults # Default model and thinking level for Codex/Claude/OpenCode
```

## User-Level Configuration (`~/.kompile/`)

| File | Managed Via | What It Controls |
| --- | --- | --- |
| `~/.kompile/chat-config.json` | `kompile configure chat`, `/config`, `/model` | Default chat mode, LLM provider, model, system prompt, auto-compaction |
| `~/.kompile/chat-profiles.json` | Chat launch profiles | Named, credential-free chat launch presets |
| `~/.kompile/harness-config.json` | `kompile configure judge`, `/judge` | Judge backend/model, enforcer switches |
| `~/.kompile/auth.json` | `kompile auth`, `/auth` | Stored provider credentials, OAuth tokens, and storage secrets (never echoed) |
| `~/.kompile/config/update.json` | `kompile update channel` | Active release channel (`prerelease` default or `stable`), startup update check settings |
| `~/.kompile/config/subagent-config.json` | `/subagent-config` | Subagent concurrency cap, model bans, token/cost/time budgets, failover routes, auto-resume, tool preloads |
| `~/.kompile/config/agent-flags.json` | Agent overrides | Per-agent CLI flag overrides |
| `~/.kompile/config/judge-defaults.json` | `/judge` | Default judge provider/model preferences |
| `~/.kompile/config/model-prices.json` | `/cost` | Custom overrides for the built-in token pricing catalog |
| `~/.kompile/config/gc-config.json` | `/gc` | Disk retention defaults (max age, total MB cap, trash grace period) |
| `~/.kompile/config/resume.json` | `/resume`, `/resume-all` | Session resume and crash-recovery defaults |
| `~/.kompile/config/terminal.json` | Terminal integration | Terminal emulator preferences for `/resume-all` |
| `~/.kompile/config/mcp-servers.json` | `kompile mcp add --scope user` | User-scoped custom MCP servers (overridden by project `.mcp.json` by name) |
| `~/.kompile/config/a2a-agents.json` | A2A integration | Remote Agent-to-Agent (A2A) peer endpoints |
| `~/.kompile/process-limits.json` | `/process-config global` | Global background process timeouts and concurrency caps |
| `~/.kompile/resource-policy.json` | `/resources global` | Global command classification (`low` / `high`) for resource-lane admission |
| `~/.kompile/hooks.json` | `/hooks` | User-scoped pre/post tool hooks |
| `~/.kompile/chat-ui-config.json` | `/ui` | Default terminal UI preset and split/inline layout |
| `~/.kompile/config/sources.json` | `/sources` | Attached peers, cloud storage buckets, and external harness sync sources |

## Project-Scoped Configuration (`<project>/.kompile/`)

| File | Managed Via | What It Controls |
| --- | --- | --- |
| `.kompile/enforcer-config.json` | `kompile configure enforcer`, `/enforcer` | Project guardrail rules, blocked shell patterns, read-before-edit, semantic rules |
| `.kompile/resource-policy.json` | `/resources` | Project-specific heavy command rules and admission ceilings |
| `.kompile/process-limits.json` | `/process-config` | Project background process timeout overrides |
| `.kompile/chat-continue.json` | `/continue`, `/continue-trigger` | Project auto-continue switch, reply text, and trigger keywords |
| `.kompile/hooks.json` | `/hooks` | Project-scoped pre/post tool hooks |
| `.kompile/lsp-check.json` | `lsp action=check` | C/C++/CUDA compile database map and default backends for fail-closed language-server checks |
| `.mcp.json` | `kompile project open`, `kompile mcp add` | Project MCP servers (Kompile + project custom MCP servers) |
| `kompile.project.json` | `kompile project init` | Project root marker and workspace metadata |

## Workspace, Crawl & Model Configuration (`~/.kompile/config/` or `<project>/config/`)

| File | What It Controls |
| --- | --- |
| `app-index-config.json` | Search index backend (local built-in index, pgvector, Chroma, or Vespa), index paths, batch sizes |
| `pipeline-config.json` | Batch sizes, worker thread counts (embedding, chunking, indexing), chunking strategy |
| `feature-flags-config.json` | Feature toggles: guardrails, query rewriting, contextual retrieval, tool gateway, graph RAG, multi-modal |
| `model-roles-config.json` | Dense/lexical retrieval models, reranking model, hybrid search weights |
| `llm-provider-config.json` | Workspace LLM provider, model, credential reference, base URL |
| `backup-config.json` | Backup schedule, retention, format |

### Hardware auto-configuration & config archives

From the Admin Console (`:8080` → **Settings**) or CLI, you can auto-detect CPU/RAM/GPU capacity to apply recommended worker and memory ceilings, and export or import all workspace settings as a portable `.zip` archive:

```bash
kompile config export --output config-backup.zip
kompile config import config-backup.zip
```

## Environment Variables

| Variable | Effect |
| --- | --- |
| `KOMPILE_UPDATE_CHANNEL` (`KOMPILE_CHANNEL`) | Override release channel (`prerelease` or `stable`) for `kompile update`, startup checks, and installers |
| `KOMPILE_NO_UPDATE_CHECK` | Set to `1` or `true` to disable automatic startup update checks (also disabled when `CI=true`) |
| `KOMPILE_INSTALL_DIR` / `KOMPILE_DIST_HOME` | Override the active Kompile installation directory (default `~/.kompile`) |
| `KOMPILE_VERSION` / `KOMPILE_VARIANT` / `KOMPILE_BASE_URL` | Override version, variant, or mirror URL in installers and `kompile update` |
| `KOMPILE_MODIFY_PATH` | Set to `0` to skip shell `PATH` profile edits during installation |
| `GITHUB_TOKEN` / `GH_TOKEN` | Optional GitHub token for authenticated release lookups |

## Quick lookup: when to configure what

| If you want to... | Use... |
| --- | --- |
| Switch update channel or disable startup update checks | `kompile update channel stable` / `kompile update channel --startup-check off` |
| Change chat provider, model, or thinking effort | `/auth`, `/model`, `/thinking`, or `kompile configure chat` |
| Cap subagent concurrency, tokens, or ban models | `/subagent-config` (`~/.kompile/config/subagent-config.json`) |
| Gate heavy builds/tests behind resource admission | `/resources` (`.kompile/resource-policy.json`) |
| Bound background process runtimes | `/process-config` (`~/.kompile/process-limits.json`) |
| Configure judge rules or workflow gates | `/judge`, `kompile configure enforcer` (`.kompile/enforcer-config.json`) |
| Install custom MCP servers | `kompile mcp add ...`; see [Custom MCP servers](../mcp/custom-servers.md) |
| Change embedding/reranking models or batch sizes | `model-roles-config.json`, `pipeline-config.json`, or `kompile configure app` |
| Back up or move workspace settings | `kompile config export` / `kompile config import` |
