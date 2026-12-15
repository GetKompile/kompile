# Using Kompile as a Memory Layer for Other Harnesses

You do not have to switch away from your preferred agent harness to use Kompile's memory, knowledge graph, or local model stack. Kompile exposes its memory, document ingestion, knowledge verification, workspace connectors, and local model runtime over **standard Model Context Protocol (MCP)** transports — and pairs them with a one-shot **agentic CLI mode** (`kompile -p` / `kompile exec`) whenever an outer harness wants Kompile to run a multi-step research or synthesis task on its own.

> [!TIP]
> - **Using Nous Research's Hermes Agent?** Jump straight to the step-by-step **[Connecting Hermes Agent to Kompile as a Memory Layer](../getting-started/hermes-memory-layer.md)** walkthrough.
> - **Building your own custom harness or IDE?** See **[Integrating Kompile Into Your Custom Harness](./custom-harness-integration.md)** for full vendor guidance covering MCP transports, OpenAI `/v1` local models, CLI `--json`, ACP v1, and the C ABI.

---

## Why put Kompile behind another harness

Most agent harnesses (including **Hermes Agent**, **OpenClaw**, **Claude Code**, and **Codex**) force a choice between a **single-machine local scratchpad** (`MEMORY.md`, `USER.md`, `CLAUDE.md`) or a **paid cloud memory service** (Honcho, Mem0, Supermemory). Kompile gives you **multi-layered persistent memory, a completely local search stack, and peer-to-peer federation** — all owned on your own disk:

- **Multiple complementary memory layers (not one flat file):**
  1. **Typed global & project Markdown memories** under **`~/.kompile/memory/`** and **`<project>/.kompile/memory/`** (`user`, `feedback`, `project`, `reference` — human-readable, git-friendly, shared across Hermes, Claude Code, Codex, Antigravity, OpenCode, and Kompile Chat).
  2. **Cross-harness history & incidents:** `transcript_search` across past sessions from multiple CLIs, file-scoped notes (`file_note`), and active project incident warnings (`incident`).
  3. **Structured memory graph + verifiable `.kgraph` knowledge bases:** Entity/relation facts (`graph.jsonl`) plus portable `.kgraph` stores built from crawled PDFs, Office docs, Markdown vaults, URLs, and workspace connectors — letting agents verify claims (`SUPPORTED` / `REFUTED` / `UNKNOWN`) with cited evidence instead of trusting lossy chat summaries.
- **100% local search stack (zero cloud vector DB or memory SaaS):** Built-in SQLite FTS5/BM25 ranking weights standing rules (`feedback` / `user`), recency, and usage frequency alongside lock-free TF-IDF semantic recall out of the box — upgrading automatically with `local-runtime` to local dense SameDiff embeddings, cross-encoder rerankers, and hybrid BM25 + dense RAG on your own CPU or GPU.
- **Persistent memory via federation (across machines & your own storage):** Search remote memories and transcripts zero-copy (`include_peers=true`, `include_sources=true`), sync scoped memory families over pinned mutual TLS (`kompile peer`) or your own S3/R2/MinIO bucket or shared folder (`kompile sources`), and lease local GPU models from a workstation — without ever shipping private memory to a third-party cloud vendor.
- **Connectors and subscriptions without leaking tokens:** `kompile auth` stores OAuth and API tokens for Google, Microsoft, Notion, Obsidian, Slack, Discord, Jira, Confluence, Email/IMAP, Reddit, ERP systems, and LLM subscriptions locally inside Kompile's encrypted credential store. External harnesses query the resulting knowledge over MCP without ever touching raw tokens.

---

## Where things live

| Folder | Scope | What Kompile stores there |
|---|---|---|
| **`~/.kompile/memory/`** | Global (all projects) | User preferences, standing rules (`feedback`), and cross-project notes |
| **`<project>/.kompile/memory/`** | Single repository / project | Architecture decisions, debugging findings, project references, and `graph.jsonl` |
| **`~/.kompile/conversations/`** | Global history | Saved session transcripts searchable via `transcript_search` |
| **`<project>/data/crawls/`** | Project knowledge | Local crawled documents, search indexes, and portable `.kgraph` files |
| **`~/.kompile/auth.json`** | Local credentials | Encrypted tokens for LLM subscriptions and workspace integrations (never returned over MCP) |

---

## Three progressive tiers

Start slim and layer on heavier capabilities only when you need them:

```mermaid
flowchart LR
    EXT["External Harness\n(Hermes · Claude Code · Codex ·\nCursor · Custom Agent)"] -->|"Standard MCP\n(stdio or HTTP /mcp + /sse)"| MCP["Kompile MCP Server\n(kompile mcp-stdio or\nkompile serve --port)"]
    EXT -.->|"Agentic one-shot / ACP\n(kompile -p / kompile exec /\nkompile chat --acp)"| AG["Kompile Agentic Loop\n(Multi-step research & synthesis)"]
    EXT -.->|"Optional OpenAI /v1\n(Model Staging :8090)"| LLM["Local Models\n(local-runtime)"]

    MCP --> T1["Tier 1: Slim CLI\nmemory · semantic_memory\nambient_garden · transcript_search"]
    MCP --> T2["Tier 2: + local-runtime\nDense embeddings · crawl_source\nrag_search · knowledge_graph · ask_graph_*"]
    MCP --> T3["Tier 3: Connectors & Sync\nintegrations · sources · peer\n(Obsidian, Notion, Slack, Drive, S3/R2)"]
```

### Tier 1 — Slim MCP memory (default install, zero ML downloads)

Works out of the box with a standard Kompile CLI install:

| Tool | Role in a memory layer |
|---|---|
| `memory` | Save, recall, search, list, supersede, and forget typed Markdown memories (`user`, `feedback`, `project`, `reference`), plus `graph.jsonl` entities/relations, **and discover/read/import third-party harness memories** (`discover_harnesses`, `read_harness`, `import_harness`, `scan_providers`) across Hermes, Claude Code, Codex, and Antigravity (`agy`) |
| `semantic_memory` | Conceptual similarity search over memory files and indexed conversation turns (`index_turn`); runs lightweight TF-IDF with zero extra install |
| `ambient_garden` | On-demand or background cleanup of stale, duplicate, or superseded memories |
| `transcript_search` | Search past conversations across Kompile and external CLIs (`claude-code`, `codex`, `agy`, `opencode`) |
| `file_note` & `incident` | File-scoped notes and historical incident warnings |
| `fetch_result` / `fetch_result_batch` | Page or filter large cached tool outputs without flooding the outer harness's context window |

### Tier 2 — Local dense embeddings, `.kgraph` reasoning & offline models (`local-runtime`)

Install the optional local runtime add-on once:

```bash
kompile install local-runtime
```

Adding `local-runtime` unlocks three capabilities locally with no external server required:

1. **Dense semantic memory**: `semantic_memory` upgrades automatically from TF-IDF to local dense embeddings (`bge-base-en-v1.5`). To keep CLI startup instant, the dense encoder loads lazily on demand (`semantic_memory action=load_encoder`) or eagerly at startup when `KOMPILE_MEMORY_DENSE_AUTOSTART=true` is set in the MCP server's environment.
2. **Offline document ingestion & verifiable facts**: Adds `crawl_source`, `crawl_documents`, `rag_search`, `knowledge_graph`, `graph_search`, `ask_graph_verify`, `ask_graph_query`, `ask_graph_explain`, and `graph_reason` so external harnesses can ingest PDFs/docs/URLs and check facts against a local `.kgraph` store.
3. **Optional local OpenAI-compatible model serving**: Start a local model via Model Staging (`kompile local-models start <model> --via-staging`, serving `/v1/models` and `/v1/chat/completions` on `:8090`) so your outer harness — or its background summarization/compaction model — can run completely offline on the same machine.

### Tier 3 — Workspace & subscription connectors + multi-machine sync

- **Workspace connectors (`integrations`)**: Configure Google (Gmail/Drive/Docs), Microsoft (OneDrive/Outlook), Notion, Obsidian vaults (with live file watching), Slack, Discord, Jira/Confluence, Email/IMAP, Reddit, or ERP connectors once via `kompile auth` or `/integrations`. The `integrations` MCP tool exposes only non-secret status and sync actions while Kompile's crawl tools ingest content into searchable memory and `.kgraph`.
- **LLM subscription connectors (`kompile auth`)**: Existing Claude, OpenAI/Codex, Gemini/Antigravity, GitHub Copilot, OpenRouter, Fireworks, and Together accounts configured in Kompile power Kompile's own graph extraction, document synthesis, and delegated subagents (`task`) — or fall back to `local-runtime` for zero-quota offline extraction.
- **Multi-machine federation (`sources` & `peer`)**: Query memories and transcripts stored on another paired workstation over pinned TLS (`include_peers=true`) or in an S3/R2/MinIO bucket or shared folder (`include_sources=true`), and even lease a workstation's local models from a thin laptop (`kompile peer listen --allow-models`).

---

## Standard MCP transports vs. agentic mode

Kompile deliberately keeps **tool serving** and **agentic execution** cleanly separated:

| Need | How to connect | Protocol / Interface |
|---|---|---|
| **Local single-session MCP** | `kompile mcp-stdio --work-dir /path/to/repo --schema-level=compact` | Standard MCP over stdio (JSON-RPC 2.0) |
| **Local shared-process MCP** | `kompile mcp-stdio --daemon --work-dir /path/to/repo --schema-level=compact` | Standard MCP over stdio bridged onto `~/.kompile/runtime/kompile.sock` (inspect with `kompile daemon`) |
| **Standard HTTP MCP (local or remote)** | `kompile serve --port 8787 --work-dir /path/to/repo` | Standard MCP **Streamable HTTP (`2025-03-26` / `2025-06-18`)** on `/mcp` and **Legacy SSE (`2024-11-05`)** on `/sse` + `/message` (plus `GET /health` and optional `--token-env`) |
| **One-shot agentic delegation** *(like `claude -p`)* | `kompile -p "Research ..."` or `kompile exec "..."` | Pipe-friendly stdout text (`-q`), JSONL event stream (`--json`), or session continuation (`-c` / `-r`) running Kompile's full agentic loop |
| **ACP v1 server (Kompile as agent)** | `kompile acp` *(or `kompile chat --acp`)* | Standard ACP v1 over stdio JSON-RPC 2.0 — gives Zed, VS Code, JetBrains, Neovim, or any ACP host Kompile's memory injection, tools, local runtime, and subscriptions |
| **ACP v1 client (Kompile hosting another agent)** | `kompile chat --acp-command <preset\|cmd>` | Kompile drives an external ACP agent (`hermes`, `opencode`, `agy`, `claude-acp`, `codex-acp`, `gemini`) and automatically attaches Kompile's MCP memory server in ACP `session/new` (`mcpServers`) |

### Connecting over ACP v1 (zero per-agent MCP config)

Agent Client Protocol (ACP) v1 lets a host attach MCP servers directly inside each `session/new` handshake via the standard `mcpServers` array:

- **Kompile driving an external ACP agent (`kompile chat --acp-command <preset|cmd>`):** Kompile automatically attaches itself as the `"kompile"` MCP server (`kompile mcp-stdio --work-dir <cwd> --schema-level=compact`) on every external ACP session — giving Hermes, OpenCode, Antigravity, Claude ACP, or Codex ACP instant access to Kompile's memory, semantic recall, `.kgraph`, and workspace connectors without editing that agent's config file.
  - To point ACP sessions at an already-running `kompile serve --port 8787` HTTP server instead of spawning stdio per session, set **`KOMPILE_ACP_MCP_URL=http://127.0.0.1:8787/mcp`** (and optionally **`KOMPILE_ACP_MCP_TOKEN`** when `--token-env` is enabled).
  - Set **`KOMPILE_ACP_MCP_DISABLE=true`** to opt out of automatic MCP injection on external ACP sessions.
- **External ACP host driving Kompile (`kompile acp`):** Editors and orchestrators (Zed, VS Code ACP Client, JetBrains, Neovim, Buzz) run `kompile acp` directly. Kompile injects pre-turn `<memory_context>`, exposes its native memory/graph/connector tools, and also mounts any client-supplied `session/new` `mcpServers`.

> [!TIP]
> **Automatic Sources & CLI visibility:** Detected third-party harness memory stores (`hermes`, `claude-code`, `codex`, `agy`, `gemini`, `qwen`, `opencode`) automatically appear as read-only `auto-detected` sources in the Web Harness (**Sources**, `/#/sources`) and `kompile sources status` for one-click browsing, federated search, and namespaced pulls — no manual attachment required. Run `kompile status` or `/status` in interactive chat to see detected external sources alongside local peer listener status and paired TLS peer reachability.

> [!TIP]
> **Keep the outer harness's tool list lean:** When using Kompile strictly as a memory and knowledge layer, filter the MCP server's tools on the client side (for example, Hermes's `tools.include` allowlist) so the outer harness loads only memory, recall, graph, and connector tools rather than Kompile's full coding/build catalog.

> [!NOTE]
> **Memory recall & latency benchmarks coming soon:** Fair head-to-head evaluations comparing Kompile's local memory and `.kgraph` layer against flat scratchpads (`MEMORY.md`/`CLAUDE.md`) and hosted cloud memory services (recall precision, token overhead, and multi-session drift) take time to run cleanly — reproducible eval suites are coming soon.

---

## Next steps

- **[Connecting Hermes Agent to Kompile as a Memory Layer](../getting-started/hermes-memory-layer.md)** — complete MCP + ACP configuration, tool allowlists, skill rules, and verification prompts
- **[Agent Client Protocol (ACP) v1 — Server & Client](./acp.md)** — bidirectional ACP presets, editor configs, client `fs/*` / `terminal/*` containment, and `/acp` commands
- **[Persistent Memory: Storage, Injection & Search](./memory.md)** — how typed memories, BM25 ranking, dense semantic search, and `ambient_garden` work under the hood
- **[How the MCP Server Works](../mcp/server-architecture.md)** — transports, schema compaction, and guardrail middleware
- **[Headless & Streaming Mode (`kompile -p` & `kompile exec`)](../cli/streaming-and-headless.md)** — running Kompile's agentic mode from scripts or another harness
- **[Peers & Sources](./peers-and-sources.md)** — syncing memories, transcripts, and models across machines
