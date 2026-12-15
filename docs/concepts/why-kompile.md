# Why Kompile: Structured Execution & Reasoning for Any Model & Any Harness

Coding agents are a crowded space — and most developers already have muscle memory and paid subscriptions in **Claude Code**, **Codex**, **OpenCode**, **Antigravity (`agy`)**, or **Cursor**.

Kompile does **not** ask you to throw those away. Instead, Kompile is an **open-source, local-first agent execution & reasoning workbench** built around three convictions:

1. **You shouldn't have to switch harnesses just to get mechanical guardrails, shared memory, or multi-machine coordination.** Plug Kompile into the agents you already use over MCP or open their sessions bilaterally in the [Web Harness](./web-harness.md).
2. **Smaller, cheaper, and local models need deterministic structure — not just better prompts.** Frontier models are expensive and crowded. Smaller and open-weight models break down fastest when forced to wade through raw shell dumps, unverified edits, and noisy context. Mechanical guardrails ([The Enforcer](./enforcer.md), bounded [Coding Tools](/coding/), fail-closed [LSP Checks](/coding/lsp), staged [Drafts](/coding/draft-workflow), [Resource Policies](/resource-policies), and [The Judge](./judge.md)) let less sophisticated models produce consistent, auditable results alongside frontier leads.
3. **Messy real-world data is the less crowded frontier — and separate modular apps keep each surface clean.** Plain vector search and prompt-only coding loops fall apart on ambiguous product catalogs, supplier spreadsheets, PDF invoices, PIM/ERP exports, and multi-hop business rules. Kompile separates its slim core harness (`:8081`) from dedicated companion apps ([Contextual Intelligence `:8083`](/getting-started/contextual-intelligence-walkthrough), [Crawl Manager `:8082`](/getting-started/crawl-manager-walkthrough), [Coding Tools `:8084`](/getting-started/companion-modules), and [Local Runtime](/getting-started/local-runtime-walkthrough)) so you only run the apps your job needs.

> [!NOTE]
> **Not an IT/SecOps MCP Gateway:** Tools like **Obot**, **Mintive (MintMCP)**, **Stacklok ToolHive**, **IBM ContextForge**, and **agentgateway** operate at the *network proxy layer* (centralized SSO/RBAC, shadow-AI blocking, PII/DLP redaction, SIEM logs). Kompile operates *inside the agent's execution loop and data reasoning layer* to make models produce consistent, verifiable work. They are **complementary** — you can run Kompile directly behind an enterprise MCP or LLM gateway.

---

## Start without displacing your existing harness

You can adopt Kompile in stages without rewriting your workflow:

1. **Stage 1 — Sidecar & Shared Workspace (zero switching cost):** Keep using Claude Code, Codex, Antigravity, or OpenCode. Attach `kompile mcp-stdio` (or open your existing external sessions inside `kompile chat --web`) to unify [Persistent Memory](./memory.md), pre-tool [Enforcer](./enforcer.md) rules, fail-closed [LSP](/coding/lsp) verification, [Drafts](/coding/draft-workflow), [Diff Index](/coding/diff-index), and [Peers & Sources](./peers-and-sources.md) across every agent and machine.
2. **Stage 2 — Messy Data & Verifiable Reasoning:** When your agents need to sort ambiguous types across catalogs, invoices, PDFs, Slack, Obsidian, or ERPs and **prove every answer with walkable references**, add `kompile install local-runtime` and `kompile install contextual-intelligence` (`:8083`).
3. **Stage 3 — Mixed-Model & Multi-Machine Fleet:** Mix cheap/open-weight APIs, local models on your GPU workstation (`kompile peer listen --allow-models`), and frontier models under one set of budgets, failover ladders, and audit logs.

---

## Vendor-switch insurance: survive quota shocks, model ping-pong & tinkering fatigue

A bare coding loop is a commodity now — nobody switches harnesses for another CLI chat prompt. In practice, developers move when a concrete failure forces their hand:

- **Quota crunches, silent effort changes & license cuts:** Teams routinely bounce between Claude Code, Codex, OpenCode, and open-weight APIs every few weeks as 5-hour/weekly quotas tighten, models regress, benign work trips safety flags, or corporate licenses consolidate. Kompile's plain-file [`.kompile/`](./anatomy-of-a-kompile-folder.md) layer keeps your federated memory, rules, transcripts, usage alarms, and failover ladders intact across every switch — turning a painful migration into a 10-second route change.
- **Trying 3%-cost open-weight or local models without quality collapsing:** Moving routine work onto DeepSeek, GLM, Kimi, or local GGUF models saves a fortune — until the cheaper model drifts on noisy context, ignores `AGENTS.md`, or claims broken code passes. Kompile's mechanical guardrails (Enforcer, bounded tools, staged Drafts, fail-closed LSP, Judge) supply the discipline cheaper models lack.
- **Engineered defaults instead of DIY extension tinkering:** Minimalist "build-your-own" harnesses are great for tinkerers, but busy engineers don't want to spend hours and tokens authoring and benchmarking custom extensions just to get reliable basics. Kompile ships battle-tested guardrails, memory injection, compaction, and peer sync out of the box while remaining configurable when you want to tune them.

---

## How Kompile compares to other agent harnesses & gateways

Every category of agent tool solves a different problem. Here is how Kompile relates to them honestly:

| Category | Examples | What they optimize for | How Kompile differs (or works with them) |
|---|---|---|---|
| **MCP gateways & enterprise AI proxies** | Obot, Mintive (MintMCP), Stacklok ToolHive, IBM ContextForge, agentgateway | Network-boundary IT/SecOps governance: SSO/IdP/RBAC, blocking shadow MCP servers, secret/PII DLP scanning, OAuth brokering, spend caps, and SIEM audit logs | **Complementary, not competing.** A network proxy controls *who can call which API* and logs traffic, but it cannot help an 8B/open-weight model pass an LSP compile check, reconcile fuzzy SKU types, or run multi-hop invoice reasoning. Kompile sits *inside* the working loop and data layer (and works cleanly behind an org's MCP/LLM gateway). |
| **Vendor CLIs** | Claude Code, Codex, Antigravity (`agy`), Gemini CLI | Deep single-vendor ergonomics tied to one lab's frontier models and subscription | **Kompile wraps and augments them.** Keep your subscriptions and native CLIs; add cross-agent memory, bidirectional Web Harness chat, Enforcer rules, LSP edit gates, diff attribution, and cross-machine peer sync. |
| **Parallel worktree wrappers** | Paradev (Superset), Conductor, Orchestrator.inc | Running multiple existing CLI agents in parallel git worktrees with a unified PR/diff board | Great for local worktree tabs. Kompile goes deeper into **mechanical execution control** (pre-tool Enforcer, cross-agent edit locks, resource lanes, staged Drafts, fail-closed LSP, Judge verification, cost/quota regression alarms), **native multi-machine peer federation** (pinned-TLS peers, remote logs, remote GPU models — no remote-desktop hacks), and **messy-data reasoning**. |
| **Open model-agnostic harnesses** | OpenCode, Goose, Pi | General-purpose or minimalist open-source coding loops across many model providers | OpenCode optimizes for zero-friction single-agent chat + bundled inference; Pi deliberately stays minimal and omits guardrails/subagents. Kompile is deliberately **opinionated for multi-model consistency** — giving smaller and mixed models bounded tools, deterministic guardrails, and modular companion apps. |
| **Cloud & enterprise software factories** | Factory, Amp | Governed software factories, analytics, cloud sandboxes/Orbs, and team-wide rollouts | Validate the need for governed, always-on agent fleets — but Amp moves execution to cloud Orbs and Factory is closed enterprise SaaS. Kompile is the **open-source (Apache-2.0), local-first, sovereign alternative** running on your own laptops, build boxes, and GPUs with zero mandatory cloud proxy. |
| **Always-on personal / learning agents** | OpenClaw, Hermes Agent | Messaging-first personal assistants (Telegram/Slack/WhatsApp), scheduled tasks, single-box scratchpad memory, and optional cloud memory plugins | Kompile shares messaging [Channels](./channels.md), scheduled loops, and skills — and goes much deeper on **memory and search**: a **multi-layered persistent memory** (typed global + project Markdown memories, incident guards, cross-harness transcript search, structured `graph.jsonl`, and verifiable `.kgraph` knowledge bases), a **100% local search stack** (SQLite FTS5/BM25 + TF-IDF out of the box, upgrading to local dense embeddings, hybrid RAG, and rerankers with `local-runtime` — zero cloud memory SaaS), and **federated memory across machines** over pinned-TLS peers and S3/R2 sources. You can also plug Kompile directly under [Hermes as its shared local memory layer](../getting-started/hermes-memory-layer.md). |

### Why federated, multi-layered, 100% local memory matters (vs. Hermes & OpenClaw)

Most personal and learning agents force a trade-off: keep memory in a **single-machine scratchpad** (`MEMORY.md` / `USER.md` on one laptop or VPS) or plug in a **third-party hosted memory service** (Honcho, Mem0, Supermemory) to get richer recall across sessions and devices. Kompile removes that trade-off:

- **Multiple complementary layers, not one flat file:** Global and per-project typed Markdown memories (`user`, `feedback`, `project`, `reference` with automatic pre-turn injection and compaction reload), open project incident warnings, cross-harness transcript search across 7+ external CLIs (including Hermes, Claude Code, Codex, and Antigravity), a structured entity/relation memory graph (`graph.jsonl`), and full `.kgraph` knowledge bases with formal claim verification (`ask_graph_verify`).
- **Completely local search stack — zero cloud dependency:** Works offline out of the box with ranked SQLite FTS5/BM25 + TF-IDF semantic search, and upgrades with `local-runtime` to local dense embeddings, cross-encoder rerankers, hybrid BM25 + dense RAG, and local `.kgraph` reasoning on your own CPU or GPU.
- **Persistent memory via federation, not cloud lock-in:** Query remote memories and transcripts live without copying (`include_peers=true`, `include_sources=true`), sync scoped memory families over pinned mutual TLS (`kompile peer`) or your own S3/R2/MinIO bucket (`kompile sources`), and keep all credentials hard-excluded.
- **Works *with* Hermes and OpenClaw too:** Keep Hermes for its messaging/learning loop and attach Kompile over MCP or ACP ([Hermes Memory Layer Walkthrough](../getting-started/hermes-memory-layer.md)) to give it Kompile's federated, multi-layered local memory stack.

> [!TIP]
> **Benchmarks & head-to-head evals coming soon:** Fair, reproducible comparisons against competing harnesses and workflows take time to run honestly — especially across mixed/smaller models, multi-turn coding sessions, and messy-data reasoning tasks. We are building public evaluation suites (using Kompile's own `/eval` and `/perf` harness) to publish real numbers on token burn, smaller-model pass rates, guardrail catch rates, and multi-hop accuracy over messy catalogs and invoices.

---

## Why separate companion apps — and what each one is for

Trying to cram a coding CLI, a PR diff reviewer, a scheduled document crawler, a knowledge-graph explorer, and a local model server into one monolithic app makes the product bloated, fragile, and confusing for everyone.

Kompile splits its architecture into **one slim core harness** plus **independent companion apps** for four practical reasons:

1. **Keep the default install fast and lightweight:** Out of the box, you only install the slim CLI and Web Harness (`:8081`). A developer who just wants coding guardrails and cloud APIs never downloads heavy local ML runtimes, OCR engines, or crawl storage they aren't using.
2. **Isolate heavy workloads and team boundaries:** A scheduled OCR/document crawl or a local LLM loading weights has a completely different resource profile than an interactive chat session — and a data/ops analyst auditing fuzzy SKU types shouldn't have to wade through terminal and code-review chrome. Separate processes mean heavy jobs don't stall chat, and each app only mounts its own endpoints.
3. **Spread apps across the hardware you already own:** Run `local-runtime` or `model-staging` on a GPU workstation, `crawl-manager` on a data box, `contextual-intelligence` for analysts, and keep only the slim CLI & Web Harness on laptops — linked over pinned-TLS peers (`kompile peer`).
4. **Install, start, update, or remove each piece independently:** Add any companion on demand with `kompile install <component>`, inspect what's installed with `kompile list`, upgrade everything together with `kompile update`, or remove an app cleanly with `kompile uninstall <component>`. Running companions auto-detect each other, and the Web Harness top bar shows one-click **Start** pills for installed companions that aren't running yet.

### What each app is for

- **CLI & Web Harness (`:8081` — installed by default):** Your daily driver and shared execution layer. Gives you terminal chat (`kompile chat`), the multi-project browser workspace (`kompile chat --web`), bidirectional sessions for Claude Code / Codex / OpenCode / Antigravity, pre-tool Enforcer and Judge guardrails, local & remote mTLS peer logs (`/logs`), peer/source management (`/sources`), workspace connectors (`/integrations`), messaging surfaces (`/channels`), cost & usage regression alarms (`/insights`), disk cleanup (`/storage`), embedded PTY terminal, and the MCP server (`kompile mcp-stdio`).
- **Contextual Intelligence (`:8083` — `kompile install contextual-intelligence`):** The dedicated workspace for **messy real-world data and verifiable reasoning**. Gives teams a Graph Explorer, Fact Sheets, GraphRAG QA (`/ask`), Ontology & Fuzzy Type Schema tools, OWL RL entailment, and entity extraction controls over portable `.kgraph` archives — so you can sort ambiguous catalogs, invoices, and ERP records and walk every reasoning trace back to its exact sources without mixing that UI into coding chat.
- **Crawl Manager (`:8082` — `kompile install crawl-manager`):** The ingestion engine for turning messy files and external systems into structured, queryable knowledge. Runs scheduled and batch crawl pools across PDFs, Office documents, Markdown, Obsidian, Notion, Slack, Jira, Confluence, Email, and ERPs in isolated worker subprocesses, with chunk/vector inspection and job controls so large ingest runs never compete with live chat.
- **Coding Tools (`:8084` — `kompile install coding-tools`):** A focused browser **PR/diff and staged-draft review UI** built specifically for reviewing agent-written code. Reads Kompile's `diff_index` and isolated `drafts.git` store so you can inspect changes attributed by agent and model, verify LSP checks, and review diffs cleanly before applying them to your working tree.
- **Local Runtime (`kompile install local-runtime`):** The zero-server local ML and reasoning engine. Unlocks folder-local dense embeddings (upgrading `semantic_memory` from lexical to dense search), hybrid RAG, document OCR/vision models, local `.kgraph` reasoning, and first-party open-weight local LLM chat (`kompile-local`) — automatically selecting the right hardware backend for your machine and sharing models over peers (`--allow-models`).
- **Model Staging (`:8090` — `kompile install model-staging`) & Pipeline Serving (`kompile install pipeline-serving`):** Dedicated local model lifecycle and pipeline execution workers. **Model Staging** handles HuggingFace downloads, format conversion (`GGUF`/`ONNX`/`SafeTensors`), graph optimization, fine-tuning/PEFT, and OpenAI-compatible `/v1` serving; **Pipeline Serving** executes versioned multi-step document, VLM, and chat pipelines in an isolated worker process.

See **[Modular Companion Apps Quickstart](../getting-started/companion-modules.md)** and **[Anatomy of a `.kompile` Folder](./anatomy-of-a-kompile-folder.md)** for installation commands, discovery order, and how all apps share `.kompile/`.

---

## When Kompile is (and isn't) the right fit

**Kompile is a strong fit when you:**
- Mix **smaller, cheaper, open-weight, or local models** with frontier models and need consistent, verifiable behavior across all of them.
- Work on **messy, ambiguous data** (large SKU catalogs, invoices, supplier spreadsheets, PDFs, PIM/ERP exports, cross-system knowledge) where plain RAG hallucinates and you need multi-hop reasoning with inspectable proof traces.
- Already use Claude Code, Codex, OpenCode, or Antigravity across **more than one machine** (laptop + build box + GPU workstation) and want one local-first workbench for memory, guardrails, logs, and remote models.
- Want an **open-source, self-hosted alternative** to closed enterprise agent platforms — with zero cloud lock-in and plain files under `.kompile/`.

**You probably want a different tool (or a complement) if you:**
- Specifically need **enterprise IT/SecOps proxy governance** (Okta/Entra SSO, org-wide DLP/PII redaction, shadow-AI device discovery, SIEM export) — use an MCP Gateway like Obot, Mintive, or Stacklok ToolHive alongside Kompile.
- Only ever run a single frontier model on one laptop for occasional ad-hoc prompts and never need guardrails, cross-agent memory, multi-machine sync, or structured data reasoning.

---

## Next steps

- **[Quick Start](../getting-started/README.md)** — Install in one command (or follow the **[Step-by-Step Manual Install](../getting-started/manual-install.md)**)
- **[Data Wrangling & Messy Catalogs](../getting-started/data-wrangling-and-logistics.md)** — See how Kompile tackles ambiguous types and multi-hop reasoning
- **[24/7 Software Factories](../getting-started/software-factories.md)** — Governed multi-agent coding across machines and models
- **[Why Kompile Is Opinionated](./opinionated-harness.md)** — Deep dive on mechanical guardrails vs. prompt-only supervision
- **[Custom Harness & Vendor Integration](./custom-harness-integration.md)** — Embed or control Kompile's memory, local search, local models, and coding tools from your own custom harness or IDE
- **[Anatomy of a `.kompile` Folder](./anatomy-of-a-kompile-folder.md)** — Everything stored on disk, what syncs across peers, and what stays local
