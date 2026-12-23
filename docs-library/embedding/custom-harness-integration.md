# Integrating Kompile Into Your Custom Harness (For Harness & IDE Vendors)

> [!NOTE]
> **Library Development** — This page is part of Kompile's separate **Library Development** site (SDKs, embedding, extensions, and codebase internals). End users running the Kompile harness do not need anything on this page.


Building your own coding agent, IDE extension, desktop AI app, or internal agent framework? You do **not** have to hand over your UI, prompt loop, or user experience to use Kompile.

Kompile is designed to be controlled programmatically from an outer harness — giving your product a **completely local, multi-layered federated memory stack, offline hybrid/graph search, compiler-first local models, bounded code intelligence, encrypted workspace connectors, and multi-machine peer sync** under an **Apache-2.0** license.

```mermaid
flowchart TB
    HOST["Your Custom Harness / IDE / Desktop App\n(Your model loop, prompts, UI & UX)"]

    HOST -->|"MCP Tools\n(stdio · --daemon · Streamable HTTP /mcp · SSE /sse)"| MCP["Kompile MCP Surface\nMemory • Local Search • .kgraph • Code/LSP/Drafts\nIntegrations • Peers • Sources • Blob Stores"]
    HOST -->|"OpenAI /v1 API\n(Model Staging :8090 / peer GPU)"| LLM["Kompile Local Models\nlocal-runtime • kompile-local • kompile-peer\nSearch • Download • Sizing • Diagnostics"]
    HOST -->|"CLI --json · Headless JSONL · ACP v1"| CTRL["Programmatic Control\nkompile explain/list/local-models --json\nkompile -p --json • --web-controls - • kompile acp"]
    HOST -.->|"Native / Mobile C ABI"| CABI["Embeddable Native Library\nkompile_harness.h (kmh_* ABI v1)"]

    MCP --> STORE["Plain-File .kompile/ Stores\n~/.kompile/ & <project>/.kompile/"]
    LLM --> STORE
    CTRL --> STORE
```

---

## 1. Choose the control interface that fits your architecture

You can keep **100% ownership of your own LLM loop** (calling Kompile strictly as a tool, search, memory, and local-model backend) or delegate whole turns/sessions to Kompile when needed:

| Interface | Who owns the agent loop? | Transport / Protocol | Exact Startup Command | Best For |
|---|---|---|---|---|
| **MCP Stdio (per-workspace or shared daemon)** | **Your harness** | JSON-RPC 2.0 over stdio (or multiplexed over `~/.kompile/runtime/kompile.sock` with `--daemon`) | `kompile mcp-stdio --work-dir <repo> --profile core --schema-level compact --daemon` | Desktop harnesses, CLIs, and multi-tab IDEs embedding Kompile tools cleanly with minimal RAM |
| **MCP HTTP Server (Streamable HTTP + Legacy SSE)** | **Your harness** | `POST/GET/DELETE /mcp` (`2025-03-26` / `2025-06-18`) + `GET /sse` & `POST /message` (`2024-11-05`) + `GET /health` | `kompile serve --port 8787 --work-dir <repo> --schema-level compact --token-env KOMPILE_MCP_TOKEN` | Multi-process harnesses, Electron/web frontends, containers, or shared local/LAN tool services |
| **OpenAI-Compatible Local Model API (`/v1`)** | **Your harness** | HTTP `/v1/models`, `/v1/chat/completions` (plus `kompile local-models ... --json` lifecycle CLI) | `kompile local-models start <model-id> --via-staging` *(default `:8090`)* | Routing your harness's main chat, worker subagents, summarization, or compaction to local open-weight models |
| **Machine-Readable CLI & Headless JSONL** | **Hybrid** (you orchestrate; Kompile runs commands or delegated turns) | CLI `--json` subcommands, `kompile -p --json` / `kompile exec --json`, or bidirectional `--input-format web-json --output-format stream-json --web-controls -` | `kompile local-models status --json`<br>`kompile -p "..." --json` | Controlling setup, local models, peer sync, GC, or delegating bounded research/crawl subtasks |
| **ACP v1 Server** | **Kompile** (driven by your editor/client) | Standard Agent Client Protocol v1 over stdio JSON-RPC 2.0 | `kompile acp` | Editors (Zed, JetBrains, VS Code, Neovim) and orchestrators that speak ACP natively |
| **Native C ABI (`kmh_*`)** | **Your mobile / native app** | 14-function C header (`kompile_harness.h`) + `libkompile_harness_android.so` (JVM-free) | Link `libkompile_harness_android.so` (ABI v1) | Android, iOS (Swift bridge), or native C/C++/Rust apps needing embedded auth, memory, streaming, and peer sync |

---

## 2. Capabilities you can drive from your harness

### A. Multi-layered, federated persistent memory (zero cloud lock-in)

Give your harness durable, inspectable memory without forcing users onto a paid cloud memory SaaS:

- **Pre-turn recall:** Call `memory` (`action="recall"`, optionally `include_harnesses=true`, `include_peers=true`, `include_sources=true`) and `incident` (`action="list"`) to inject standing user/project rules and active warnings into your own system prompt.
- **Post-turn capture & gardening:** Write typed Markdown memories (`user`, `feedback`, `project`, `reference`) via `memory` (`action="save"`), index turns into vector search via `semantic_memory` (`action="index_turn"`), and keep the store tidy with `ambient_garden`.
- **Cross-harness continuity:** `memory` (`action="discover_harnesses"` / `read_harness` / `import_harness`) and `transcript_search` read existing memories and history across Claude Code, Codex, Antigravity (`agy`), Hermes, Gemini, Qwen, and OpenCode — so users adopting your harness keep their history immediately.
- **Multi-machine federation:** Users who pair machines via `kompile peer` or attach S3/R2/MinIO via `kompile sources` automatically get zero-copy remote memory and transcript recall inside your harness.

See **[Persistent Memory](./memory.md)** and **[Using Kompile as a Memory Layer for Other Harnesses](./memory-layer-for-other-harnesses.md)**.

### B. 100% local search & verifiable knowledge graphs (`.kgraph`)

Every search tier runs locally on the user's machine with zero external database setup:

- **Default slim install (zero ML downloads):** Ranked SQLite FTS5/BM25 memory recall, lock-free TF-IDF `semantic_memory`, `transcript_search`, and local code search (`local_code_index`, `code_search`, `code_graph`).
- **With `local-runtime` (`kompile install local-runtime`):** Unlocks local dense SameDiff embeddings, hybrid BM25 + dense `rag_search` / `knowledge_search`, offline document ingestion (`crawl_source` / `crawl_documents` across 18+ loaders including PDFs, Office docs, and OCR/VLMs), and verifiable `.kgraph` reasoning (`knowledge_graph`, `ask_graph_verify`, `ask_graph_query`, `ask_graph_explain`, `graph_reason`) returning structured evidence and walkable reasoning traces.

### C. Local models & hardware-accelerated inference (`local-runtime`)

Use Kompile as your harness's **local model manager and OpenAI-compatible inference engine** instead of asking users to install Ollama or juggle Python environments:

```bash
# Discover, download, inspect, and control local models programmatically (--json on every command)
kompile local-models status --json
kompile local-models search "Qwen" --limit 10 --json
kompile local-models download <owner/repo> --json
kompile local-models list --json

# Tune prefill/KV cache sizing or diagnostics from your harness settings UI
kompile local-models config <model-id> --max-prefill 16k --max-kv-cache 32k --prefill-chunk 2048 --json
kompile local-models diagnostics --log-level WARN --json

# Start an OpenAI-compatible /v1 endpoint (:8090 via staging) and point your harness at it
kompile local-models start <model-id> --via-staging --json
kompile local-models restart <model-id> --json
kompile local-models stop <model-id> --json

# Or discover GPU models hosted on a paired workstation over pinned TLS
kompile local-models peers --json
```

- **OpenAI-compatible serving:** Point your harness's OpenAI client at `http://127.0.0.1:8090/v1` (`/v1/models`, `/v1/chat/completions`) for offline chat, background summarization, or cheap subagent workers.
- **Inline folder-local ML pipelines:** Call the `model_runtime` and `pipeline` MCP tools to convert, optimize, and execute local OCR, VLM, embedding, or custom SameDiff pipelines inside a project directory.
- **Compiler-first cross-backend runtime:** One unified engine across NVIDIA CUDA/Triton, AMD ROCm/ZLUDA, Vulkan, Apple Silicon, and CPU supporting both inference and local LoRA/QLoRA training. See **[Local Models & `local-runtime`](/local-models/)** and **[How the Local Runtime Works](../local-models/runtime-architecture.md)**.

### D. Bounded coding tools, verification & multi-agent coordination

Make smaller, cheaper, and mixed models behave consistently inside your own harness loop by delegating risky workspace operations through Kompile's MCP tools:

- **Bounded code exploration:** `read`, `read_batch`, `grep`, `grep_batch`, `glob`, `file_context`, `local_code_index`, `code_search`, `code_graph` — all backed by `ToolResultReferenceCache` so large outputs return compact `ref:ID` handles instead of blowing out your context window.
- **Fail-closed verification & review:** `lsp` (`action="check"` across 30+ languages and C/C++/CUDA compile databases), isolated `draft` / `draft_batch` staging (`.kompile/drafts.git`), attributable `diff_index`, `build` provenance, and `test_milestone`.
- **Multi-agent safety:** `edit_coordinator` file locks and message bus, deterministic `EnforcerToolCallGuard` pre-tool checks, and `HighMemoryToolCallGuard` resource admission lanes.

### E. Encrypted workspace connectors, peers & channels (zero token exposure)

Let Kompile own secret storage (`0600` `~/.kompile/auth.json` and pinned-TLS `~/.kompile/peer/identity/`) while your harness drives higher-level actions:

- **Read-only workspace connectors (`integrations`):** Obsidian + NoteSync, Notion, Google (Gmail/Drive/Docs), Microsoft (OneDrive/Outlook), Slack, Discord, Jira, Confluence, Email/IMAP, Reddit, and ERPs — secrets are never returned over MCP or `--json` output.
- **Peer & blob-store federation (`peer`, `sources`, `blob_store`):** Pinned-TLS peer discovery, remote search, state sync, runtime artifact transfers, S3/R2/MinIO archive sync, and authenticated read-only **remote peer log browsing** (`peer` MCP `logs` / `log`, CLI `kompile peer logs` / `log`).
- **Messaging surfaces (`channel`):** Optional Telegram, Slack, Discord, WhatsApp, and Email delivery and inbound routing.

---

## 3. Vendor engineering best practices

1. **Keep tool schemas lean for your models:** Always pass `--schema-level compact` and either select a narrow `--profile` (`minimal`, `explore`, `core`, or `custom`) or filter `tools/list` on your client side (for example, exposing only `memory`, `semantic_memory`, `transcript_search`, `rag_search`, and `ask_graph_*` when using Kompile as a memory & search backend).
2. **Share one process across tabs or workers:** Pass `--daemon` on `kompile mcp-stdio` (multiplexed over `~/.kompile/runtime/kompile.sock`, auto-reaped on idle) or run a single `kompile serve --port <port> --token-env <VAR>` HTTP MCP server instead of spawning a separate JVM per chat pane.
3. **Pass `--transcript-id <your-session-id>`:** Binding your harness's session ID to `kompile mcp-stdio` ensures `diff_index`, `tool_call_catalog`, `test_milestone`, `edit_coordinator`, and activity logs attribute every call back to the right session in your UI.
4. **Support `ref:ID` cached handles cleanly:** When a Kompile tool output exceeds the inline cap, Kompile returns `[Full result cached as ref:ID — N chars, M lines]`. Expose `fetch_result` / `fetch_result_batch` (with `offset`, `limit`, `pattern`) so your agent pulls only the slice it needs.
5. **Keep startup instant with lazy dense encoders:** By default `KOMPILE_MEMORY_DENSE_AUTOSTART=false`, so Kompile starts in milliseconds even when `local-runtime` is installed and loads the local dense encoder lazily on demand (via `semantic_memory action=load_encoder`) or eagerly if you opt in.
6. **Probe installed capabilities with `--json`:** Call `kompile explain --json` and `kompile list --json` at startup to discover which companion overlays (`local-runtime`, `contextual-intelligence`, `crawl-manager`, `coding-tools`, `model-staging`) and peers are present before lighting up optional UI panels.

---

## 4. Packaging, licensing & boundaries

- **Slim core + opt-in overlays:** Ship or bootstrap against the backend-agnostic **`cli-harness`** (~58 MB portable archive or native binary — zero GPU drivers or ML payload), and install `local-runtime` or other companions on demand via `kompile install <component>`.
- **Zero-secret JSON contract:** Neither MCP responses nor `--json` CLI outputs return raw API keys, OAuth tokens, or peer private keys. HTTP MCP (`kompile serve --port`) enforces loopback `Origin` checks and supports Bearer auth via `--token-env`.
- **Apache-2.0 license:** Open-source and commercial harness vendors can integrate, bundle, or build on Kompile freely. *(If your harness implements its own consumer OAuth flows for third-party model labs, register and manage your own vendor OAuth client credentials per each lab's terms.)*

---

## Related guides

- **[How the Kompile MCP Server Works](../mcp/server-architecture.md)** — transports (`mcp-stdio`, `--daemon`, Streamable HTTP `/mcp`, Legacy SSE `/sse`), profiles, schema compaction, and middleware pipeline
- **[Using Kompile as a Memory Layer for Other Harnesses](./memory-layer-for-other-harnesses.md)** — 3-tier memory architecture and real-world example with Hermes Agent
- **[Headless & Streaming Mode (`kompile exec` & `stream-json`)](../cli/streaming-and-headless.md)** — one-shot `-p` / `exec`, JSONL event streams, and `--web-controls` bidirectional framing
- **[ACP v1 (Server & Client)](./acp.md)** — integrating over standard Agent Client Protocol v1
- **[Embeddable Mobile Harness (C ABI)](./mobile-embeddable-harness.md)** — embedding `libkompile_harness_android.so` via `kompile_harness.h` (`kmh_*`)
- **[Anatomy of a `.kompile` Folder](./anatomy-of-a-kompile-folder.md)** — exact on-disk layout, syncable families, and secret exclusions
- **[Local Models & `local-runtime`](/local-models/)** — `kompile local-models`, OpenAI `/v1` serving, sizing, and diagnostics
