# Walkthrough: Connecting Hermes Agent to Kompile as a Memory Layer

This guide shows how to connect **Nous Research's Hermes Agent** to **Kompile** as a local-first memory, semantic recall, knowledge graph, and workspace-connector layer — using standard **MCP** transports (`kompile mcp-stdio` or `kompile serve --port`), bidirectional **ACP v1** (`hermes acp` and `kompile acp`), and optional one-shot agentic delegation (`kompile -p` / `kompile exec`).

> [!NOTE]
> **Looking for the general architecture across harnesses?** See **[Using Kompile as a Memory Layer for Other Harnesses](../concepts/memory-layer-for-other-harnesses.md)**.

---

## 1. Where things live & how Hermes and Kompile divide the work

Before editing any config, it helps to know the three folders involved:

| Folder | Owned by | What lives here |
|---|---|---|
| **`~/.hermes/`** | Hermes Agent | `config.yaml`, `.env`, profiles, skills, and Hermes's built-in scratchpad (`memories/MEMORY.md` & `USER.md`) |
| **`~/.kompile/`** | Kompile (global) | Global Markdown memories (`memory/`), encrypted credentials (`auth.json`), paired peers, and cached models |
| **`<project>/.kompile/`** | Kompile (project) | Project-scoped memories (`memory/`), `graph.jsonl`, incidents, and logs |

Hermes always keeps its lightweight built-in `MEMORY.md` and `USER.md` active. Rather than replacing them, let each system do what it is best at:

- **Hermes built-in memory (`USER.md` / `MEMORY.md`)** holds short persona notes and user identity cues.
- **Kompile (`memory`, `semantic_memory`, `transcript_search`, `.kgraph`, `peer`/`sources`)** gives Hermes a **multi-layered, completely local search stack and federated memory** without needing a hosted cloud memory plugin: durable global + project typed memories (`feedback` / `project` / `reference`), cross-harness history across Claude Code / Codex / Antigravity / OpenCode, 100% local BM25 + TF-IDF/dense hybrid search, verifiable `.kgraph` facts from crawled documents and workspace connectors, and pinned-TLS peer/S3 federation across all your machines.

```mermaid
flowchart LR
    H["Hermes Agent\n(CLI · TUI · Desktop · Gateway)"] -->|"MCP stdio (kompile mcp-stdio)\nor HTTP (kompile serve --port 8787)"| K["Kompile MCP Server\n(filtered via tools.include)"]
    H -.->|"Optional: agentic research\n(kompile -p / kompile exec)"| AG["Kompile Agentic Mode"]
    H -.->|"Optional: local model /v1\n(Model Staging :8090)"| M["Kompile Local Models"]

    K --> MEM["Memory & History\nmemory · semantic_memory\nambient_garden · transcript_search"]
    K --> KG["Docs & Knowledge Graph\ncrawl_source · rag_search\nknowledge_graph · ask_graph_*"]
    K --> INT["Connectors & Federation\nintegrations · sources · peer"]
```

---

## 2. Prerequisites

1. **Hermes Agent** installed (`hermes --version`).
2. **Kompile CLI** installed (`kompile --version`) — see **[Installation](./installation.md)**.
   - The default slim install is enough for **Tier 1** (Markdown memory, BM25 + TF-IDF semantic recall, gardening, transcript search, and peer/source sync).
   - Add **`kompile install local-runtime`** when you want **Tier 2** (local dense embeddings, offline document crawling, `.kgraph` fact verification, and local models).

---

## 3. Tier 1: Connect Hermes to Kompile over standard MCP

Hermes supports both **stdio** and **HTTP** MCP servers under `mcp_servers:` in `~/.hermes/config.yaml`, and supports `tools.include` allowlists (including `*` globs). Filtering with `tools.include` keeps Hermes's prompt lean by exposing only Kompile's memory and recall tools instead of Kompile's full coding/build catalog.

Pick the transport that fits how you run Hermes:

### Option A — Local stdio (zero ports, simplest per-project setup)

Add this block to **`~/.hermes/config.yaml`**:

```yaml
mcp_servers:
  kompile_memory:
    command: "kompile"
    args:
      - "mcp-stdio"
      - "--work-dir"
      - "/path/to/your/project"
      - "--schema-level=compact"
    tools:
      include:
        - "memory"
        - "semantic_memory"
        - "ambient_garden"
        - "transcript_search"
        - "file_note"
        - "incident"
        - "fetch_result*"
```

> [!TIP]
> **Running multiple Hermes profiles or Desktop + Gateway concurrently?** Add `"--daemon"` to `args` so every Hermes session shares one auto-managed local background process over `~/.kompile/runtime/kompile.sock` instead of spawning separate processes. Check its status anytime with `kompile daemon`.

### Option B — Standard MCP HTTP (`kompile serve --port`)

Use HTTP mode when you want a single persistent Kompile MCP server reachable across multiple Hermes profiles, containers, or machines over standard **Streamable HTTP (`2025-03-26` / `2025-06-18`)** on `/mcp` (or **Legacy SSE (`2024-11-05`)** on `/sse` + `/message`):

```bash
# Start Kompile's standard MCP HTTP server (loopback 127.0.0.1 by default)
kompile serve --port 8787 --work-dir /path/to/your/project --schema-level compact

# Optional: require a Bearer token (recommended for non-loopback binds) and run detached
export KOMPILE_MCP_TOKEN="replace-with-strong-random-token"
kompile serve --port 8787 --work-dir /path/to/your/project --token-env KOMPILE_MCP_TOKEN --detach
```

Verify readiness:

```bash
curl http://127.0.0.1:8787/health
```

Then point **`~/.hermes/config.yaml`** at `/mcp`:

```yaml
mcp_servers:
  kompile_memory:
    url: "http://127.0.0.1:8787/mcp"
    # Optional when --token-env is enabled (put KOMPILE_MCP_TOKEN in ~/.hermes/.env):
    # headers:
    #   Authorization: "Bearer ${KOMPILE_MCP_TOKEN}"
    tools:
      include:
        - "memory"
        - "semantic_memory"
        - "ambient_garden"
        - "transcript_search"
        - "file_note"
        - "incident"
        - "fetch_result*"
```

Reload MCP servers inside Hermes (or restart your session):

```text
/reload mcp
```

Hermes registers each tool under the `mcp_<server>_<tool>` naming convention — for example `mcp_kompile_memory_memory`, `mcp_kompile_memory_semantic_memory`, and `mcp_kompile_memory_transcript_search`. You can inspect or toggle individual tools anytime with `hermes mcp configure kompile_memory`.

### Discover, read, and import existing harness memories (`discover_harnesses`, `read_harness`, `import_harness`)

Kompile's `memory` tool automatically discovers read-only memories stored by **Hermes**, **Claude Code**, **Codex**, and **Antigravity (`agy`)** (plus Gemini, Qwen, and OpenCode) without exposing any credential, `.env`, or settings files:

| Harness (`harness=`) | Discovered locations | Env override |
|---|---|---|
| **`hermes`** | `~/.hermes/memories/` (`MEMORY.md`, `USER.md`), `~/.hermes/profiles/<profile>/memories/`, project `.hermes/memories/` | `HERMES_HOME` |
| **`claude-code`** *(alias `claude`)* | `~/.claude/projects/<project>/memory/`, `~/.claude/CLAUDE.md`, project `CLAUDE.md` / `.claude/memory/` | `CLAUDE_CONFIG_DIR` |
| **`codex`** | `~/.codex/memories/`, `~/.codex/AGENTS.md`, `~/.codex/rules/`, project `AGENTS.md` / `.codex/memory/` | `CODEX_HOME` |
| **`agy`** *(alias `antigravity`)* | `~/.gemini/antigravity-cli/{knowledge,brain}` & Desktop `~/.gemini/antigravity/{knowledge,brain}` (skipping `.system_generated/` & `scratch/`), project `.agent/rules/` | `AGY_HOME` |

From Hermes (or any MCP client), you can:
- List detected harnesses and files: `memory action="discover_harnesses"` (optional `harness="hermes"|"claude"|"codex"|"agy"`)
- Read a specific file directly: `memory action="read_harness" harness="hermes" file="profiles/work/memories/MEMORY.md"`
- Search across Kompile + all third-party harnesses: `memory action="search" query="..."` or `memory action="recall" query="..." include_harnesses=true`
- Import an existing memory into Kompile's typed store: `memory action="import_harness" harness="hermes" file="memories/MEMORY.md" memoryType="user"`
- **Web Harness & CLI Sources (automatic):** Any detected `hermes`, `claude-code`, `codex`, `agy`, `gemini`, `qwen`, or `opencode` memory store automatically appears as an `auto-detected` read-only source in **Sources** (`/#/sources`) and `kompile sources status` — ready to browse, search, test, or pull into Kompile memory without manual attachment (and pulling safely namespaces filenames like `imported-hermes-MEMORY.md` so Kompile's own `MEMORY.md` is never overwritten).
- **CLI status & peer connectivity:** Run `kompile status` (or `/status` inside `kompile chat`) to view local peer identity, listener status, paired TLS peer reachability/latency, and all detected external harness sources in one place.

### Teach Hermes when to use Kompile memory

Because MCP is agent-driven, add a short routing rule to Hermes (in `~/.hermes/memories/MEMORY.md` or a Hermes skill) so Hermes consistently reads from and writes to Kompile:

```markdown
## Kompile Memory Layer Rules
- Keep short personal/persona notes in Hermes's built-in USER.md / MEMORY.md.
- At the start of any project task, recall relevant context from Kompile using
  `mcp_kompile_memory_memory` (`action="recall"`, `query="<topic>"`) and
  `mcp_kompile_memory_semantic_memory` (`action="search"`, `query="<topic>"`).
- When asked about prior discussions or work done in other coding CLIs, search
  with `mcp_kompile_memory_transcript_search`.
- Save durable architecture decisions (`type="project"`), standing corrections
  (`type="feedback"`), and runbook links (`type="reference"`) to Kompile via
  `mcp_kompile_memory_memory` (`action="save"`).
- Periodically clean up duplicate or outdated entries with `mcp_kompile_memory_ambient_garden`.
```

---

## 4. Tier 2: Local dense embeddings, `.kgraph` facts & offline models (`local-runtime`)

Install Kompile's local runtime overlay once:

```bash
kompile install local-runtime
```

### Enable dense semantic embeddings

With `local-runtime` installed, `semantic_memory` upgrades automatically from TF-IDF to local dense embeddings (`bge-base-en-v1.5`). You can load the encoder on demand (`semantic_memory action=load_encoder`) or eagerly at MCP startup by adding `env:` to your stdio block (or setting it in the shell running `kompile serve`):

```yaml
mcp_servers:
  kompile_memory:
    command: "kompile"
    args: ["mcp-stdio", "--work-dir", "/path/to/your/project", "--schema-level=compact"]
    env:
      KOMPILE_MEMORY_DENSE_AUTOSTART: "true"
```

### Add document ingestion & verifiable knowledge-graph tools

Expand `tools.include` in `~/.hermes/config.yaml` to give Hermes local document search and verifiable `.kgraph` memory:

```yaml
    tools:
      include:
        # Tier 1: Markdown & semantic memory + cross-harness history
        - "memory"
        - "semantic_memory"
        - "ambient_garden"
        - "transcript_search"
        - "file_note"
        - "incident"
        - "fetch_result*"
        # Tier 2: Local document crawls, hybrid RAG & verifiable .kgraph facts
        - "crawl_source"
        - "crawl_documents"
        - "rag_search"
        - "knowledge_graph"
        - "graph_search"
        - "ask_graph_*"
        - "graph_reason"
```

Hermes can now ingest a PDF, folder, or URL via `crawl_source` and later verify factual claims with `ask_graph_verify` (`SUPPORTED`, `REFUTED`, or `UNKNOWN` with cited evidence) instead of guessing from compressed chat history.

### Optional: Point Hermes at a Kompile local model (`/v1`)

If you also want Hermes (or Hermes's auxiliary summarization/compression model) to run against an open-weight model locally with zero API fees, start a model via Kompile Model Staging (`:8090`, which serves OpenAI-compatible `/v1/models` and `/v1/chat/completions`):

```bash
kompile local-models download Qwen/Qwen2.5-7B-Instruct-GGUF
kompile local-models start Qwen/Qwen2.5-7B-Instruct-GGUF --via-staging
```

Then configure a custom OpenAI-compatible provider in Hermes pointing at `http://127.0.0.1:8090/v1`.

---

## 5. Tier 3: Workspace connectors, subscriptions & multi-machine memory

### Connect external workspaces without exposing tokens to Hermes

Configure external knowledge sources once inside Kompile — either via `kompile auth`, the `/integrations` chat command, or the Web Harness **Connections** dialog (`kompile chat --web`):

- **Obsidian vaults** (local path + optional live file watching)
- **Notion**, **Slack**, **Discord**, **Google (Gmail / Drive / Docs)**, **Microsoft (OneDrive / Outlook)**, **Atlassian (Jira / Confluence)**, **Email / IMAP**, **Reddit**, and **ERP** connectors

Add `"integrations"` to Hermes's `tools.include` list. By design, Kompile stores all OAuth tokens and app passwords encrypted in `~/.kompile/auth.json` and **never** returns secrets over MCP — Hermes can check integration status, trigger Obsidian/Notion pulls, and crawl or query indexed knowledge without ever holding credentials in `~/.hermes/.env`.

### Reuse your existing LLM subscriptions for extraction

Any LLM subscriptions configured via `kompile auth login` (Claude, OpenAI/Codex, Gemini/Antigravity, GitHub Copilot, OpenRouter, Fireworks, Together) — or `local-runtime` for offline, zero-quota runs — power Kompile's own knowledge-graph extraction, document synthesis, and optional subagent research (`task`). You do not need a separate paid memory-provider subscription.

### Sync memories & transcripts across machines (`sources` & `peer`)

Add `"sources"` and `"peer"` to `tools.include` (or pass `include_peers=true` / `include_sources=true` to `memory` and `transcript_search`) to search memories across:

- **Paired workstations over pinned TLS** (`kompile peer`) — e.g., Hermes on a laptop querying memories, transcripts, and `.kgraph` stores hosted on a desktop GPU box.
- **Team object storage or shared folders** (`kompile sources` for S3, Cloudflare R2, MinIO, or NFS/SMB).

See **[Connecting Peers & Remote Storage](./peer-walkthroughs.md)** for pairing steps.

---

## 6. Agentic delegation (`kompile -p` / `kompile exec`)

Standard MCP gives Hermes fine-grained memory and graph tools. When you instead want Hermes to delegate an entire multi-step research, crawl, or synthesis task to **Kompile's own agentic loop** (similar to invoking `claude -p`), call Kompile headlessly from Hermes's terminal tool or a custom skill:

```bash
# One-shot agentic prompt with Kompile's memory, tools, local models & subscriptions
kompile -p "Search project memory and past transcripts for all decisions about OAuth token refresh, and summarize open risks." -q

# Machine-readable JSONL event stream for scripts or Hermes skills
kompile -p "Crawl ./docs/specs and verify whether rate limiting is per-tenant." --json

# Continue the previous headless session
kompile -p "Now save the verified summary as a project memory." -c -q
```

`kompile -p` is a top-level shorthand for `kompile exec` and supports `-q` (final answer only), `--json` (JSONL stream), `-c` / `-r <id>` (session resume), `--model`, `--agent`, `-C <dir>`, and `--timeout`. For persistent bidirectional sessions, Kompile also speaks standard ACP v1 via `kompile chat --acp`.

---

## 7. Using Hermes and Kompile together over ACP v1

Both **Hermes Agent** (`hermes acp`) and **Kompile** (`kompile acp`) speak **Agent Client Protocol (ACP) v1** over stdio JSON-RPC 2.0. That gives you two clean ACP workflows alongside (or instead of) editing `~/.hermes/config.yaml`:

### Workflow A — Launch Hermes over ACP from Kompile (automatic MCP memory injection)

Kompile includes a built-in **`hermes`** ACP preset (`hermes acp`). When Kompile drives an external ACP agent, it automatically attaches Kompile's MCP server into the ACP `session/new` `mcpServers` list — and Hermes always mounts client-supplied `session/new` `mcpServers` for that session (even without editing `~/.hermes/config.yaml`).

1. **Enable Hermes ACP once** (see Hermes's ACP guide) and verify it responds cleanly:
   ```bash
   hermes acp --check
   ```
2. **Start a Kompile session backed by `hermes acp`** (automatically injects `kompile mcp-stdio` for your working directory):
   ```bash
   kompile chat --acp-command hermes
   # Or switch inside an active Kompile chat session:
   # /acp connect hermes
   ```
3. **Optional — share a running `kompile serve --port 8787` HTTP MCP server** across ACP sessions instead of spawning `mcp-stdio` per session:
   ```bash
   kompile serve --port 8787 --work-dir /path/to/your/project --token-env KOMPILE_MCP_TOKEN --detach

   export KOMPILE_ACP_MCP_URL="http://127.0.0.1:8787/mcp"
   export KOMPILE_ACP_MCP_TOKEN="${KOMPILE_MCP_TOKEN}"
   kompile chat --acp-command hermes
   ```

> [!NOTE]
> Inside Kompile Chat, `kompile chat --acp-command hermes` also enforces workspace root containment on client `fs/*` and `terminal/*` requests while giving Hermes access to Kompile's memory, semantic search, `.kgraph`, and workspace connectors. Set `KOMPILE_ACP_MCP_DISABLE=true` if you ever want to connect without attaching Kompile's MCP server.

### Workflow B — Run Hermes and Kompile side-by-side in an ACP editor (Zed, VS Code, JetBrains)

If your editor is the ACP host, register both **`hermes acp`** and **`kompile acp`** in your editor's ACP settings (for example, Zed's `settings.json`):

```json
{
  "agent_servers": {
    "Hermes": {
      "command": "hermes",
      "args": ["acp"]
    },
    "Kompile": {
      "command": "kompile",
      "args": ["acp"]
    }
  }
}
```

- **Hermes** reads and writes the shared memory store through `kompile_memory` in `~/.hermes/config.yaml` (pointing at `kompile mcp-stdio` or `http://127.0.0.1:8787/mcp`). Note that in Hermes's `platform_toolsets.acp`, Hermes loads every enabled `mcp_servers` entry by default unless you restrict `platform_toolsets.acp` explicitly (if you customize `platform_toolsets.acp`, include `kompile_memory` in that list).
- **Kompile** (`kompile acp`) uses the exact same `<project>/.kompile/memory/`, `~/.kompile/memory/`, and `.kgraph` archives natively — so switching between a Hermes thread and a Kompile thread inside the same editor shares one continuous memory layer. *(Make sure you have configured a default provider via `kompile chat --setup`, or pass `--provider` and `--model` in `args`.)*

---

## 8. Optional custom extension: Native Hermes `MemoryProvider` plugin

The MCP setup above works out of the box today with zero custom code, with Hermes deciding when to call Kompile's tools.

If you later want **automatic per-turn hooks** (non-blocking pre-turn recall, post-turn turn indexing, and session-end capture — matching Hermes's pluggable `memory.provider` lifecycle used by Honcho, OpenViking, Mem0, and Supermemory), a thin Python plugin under `~/.hermes/plugins/kompile-memory/` can talk directly to `kompile serve --port 8787` (`/mcp`) and map Hermes's provider hooks onto Kompile's standard MCP tools:

| Hermes `MemoryProvider` hook | Kompile MCP call over `http://127.0.0.1:8787/mcp` |
|---|---|
| System prompt context & pre-turn `prefetch` | `memory` (`action="recall"`) + `semantic_memory` (`action="search"`) |
| Post-turn `sync_turn` *(already secret-scrubbed by Hermes)* | `semantic_memory` (`action="index_turn"`) |
| `on_session_end` / compaction capture | `memory` (`action="save"`) + periodic `ambient_garden` |

---

## 9. Verify your setup

Run these three prompts inside Hermes after reloading MCP (`/reload mcp`):

1. **Save and recall across sessions:**
   > *"Save a standing feedback rule in Kompile memory: always run smoke tests before tagging a release."*
   Start a new Hermes session and ask:
   > *"What standing rules do we have in Kompile memory about releases?"*
   Confirm Hermes calls `mcp_kompile_memory_memory` and returns the saved rule (and check `<project>/.kompile/memory/MEMORY.md` on disk).
2. **Cross-harness transcript search:**
   > *"Search Kompile transcripts for our last discussion about authentication."*
   Confirm Hermes searches past Kompile and external CLI sessions via `mcp_kompile_memory_transcript_search`.
3. **Verifiable document recall *(Tier 2 with `local-runtime`)*:**
   > *"Crawl `./README.md` with Kompile `crawl_source`, then check what the knowledge graph knows about the project."*

---

## 10. Troubleshooting

| Symptom | Likely cause & fix |
|---|---|
| Hermes prompt feels bloated or slow after adding Kompile | Add `tools.include` to `mcp_servers.kompile_memory` in `~/.hermes/config.yaml` so only memory/knowledge tools are registered (instead of Kompile's full 100+ tool catalog). |
| `kompile serve --port 8787` returns `401 Unauthorized` | `--token-env` is enabled; verify `Authorization: Bearer ${KOMPILE_MCP_TOKEN}` in `config.yaml` matches the env var in `~/.hermes/.env`. |
| `kompile serve --port 8787` returns `403 Forbidden` from a browser/proxy | Loopback bindings reject non-loopback `Origin` headers to prevent DNS rebinding; bind with `--host` + `--token-env` if serving across hosts. |
| `semantic_memory` uses keyword/TF-IDF instead of dense vectors | Install `local-runtime` (`kompile install local-runtime`) and either call `semantic_memory action=load_encoder` or set `KOMPILE_MEMORY_DENSE_AUTOSTART=true`. |
| Multiple Hermes profiles use too much RAM with stdio | Add `"--daemon"` to `mcp-stdio` args (so profiles share `~/.kompile/runtime/kompile.sock`) or switch to a single `kompile serve --port 8787` instance. |

---

## Next steps

- **[Using Kompile as a Memory Layer for Other Harnesses](../concepts/memory-layer-for-other-harnesses.md)** — tiers, storage scopes, and protocol summary
- **[Persistent Memory: Storage, Injection & Search](../concepts/memory.md)** — full memory ranking, superseding, and gardening guide
- **[Headless & Streaming Mode (`kompile -p` & `kompile exec`)](../cli/streaming-and-headless.md)** — scripting Kompile's agentic mode
- **[Authentication, Channels & Sources](../cli/auth.md)** — setting up Obsidian, Notion, Slack, Google, Microsoft, Jira/Confluence, and LLM subscriptions
