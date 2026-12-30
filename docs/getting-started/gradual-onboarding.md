---
title: Gradual Onboarding — Workspace, Fork, or Complementary Grounding
description: Three ways into Kompile with zero lock-in — run the Complete Workspace (Chat -> Kourier -> use-case tracks), Build a Fork / Keep Your Own Harness (MCP/ACP sidecar, tmux & peer primitives, Spins), or Add Complementary Reasoning & Grounding (.kgraph, ontologies, proof traces, and evals alongside any agent).
---

# Gradual Onboarding: Choose Your Path & Escalate One Component at a Time

You do **not** need to install every Kompile module — and you do **not** need to replace your current coding CLI, agent loop, or `tmux` workflow — to get value on day one.

Start through whichever of the **three doors** matches how you actually work today, then add components only when a real bottleneck shows up. Everything stays in plain `~/.kompile/` and `<project>/.kompile/` folders so you can move between paths or step back down at any time without migrating databases.

---

## Pick Your Entry Path

| Entry Path | Best For | Start In 60 Seconds | Natural Next Step |
|---|---|---|---|
| **[Path 1 · Complete Workspace](#path-1-complete-workspace-chat-kourier-use-case-tracks)** | Teams and solo builders who want one local-first CLI & browser workspace (`:8081`) with built-in memory, guardrails, scheduling, and companion apps | `kompile onboard && kompile chat --web` | Add **Kourier (`:8085`)** for async scheduling & inbox triage, then branch by use case |
| **[Path 2 · Build a Fork / Keep Your Harness](#path-2-build-a-fork-or-keep-your-own-harness)** | Harness-hoppers (Claude Code / Codex / OpenCode / agy), founders forking **Hermes** or custom loops, **`tmux` + local-model** power users, and teams shipping vertical **Spins** | `kompile mcp-stdio` / `kompile serve --port` (`tools.include`), `kompile peer listen --allow-models`, or `kompile.spin.yaml` | Layer in cross-harness memory, `kompile eval`, Kourier as a read-only watcher, or package your own Spin |
| **[Path 3 · Add Complementary Reasoning & Grounding](#path-3-add-complementary-reasoning-grounding)** | Anyone who already has an agent or model (frontier **or** small local) and needs verifiable `.kgraph` facts, fuzzy types, proof traces, and multi-hop QA without switching chat UIs | `kompile install local-runtime` → `crawl_source` → `ask_graph_verify` / `ask_graph_explain` | Add **Contextual Intelligence (`:8083`)** for visual graph/ontology editing and **Crawl Manager (`:8082`)** for scheduled connectors |

```mermaid
flowchart TD
    START["How do you want to enter Kompile?"]

    START -->|"Run Kompile as my<br/>primary workspace"| P1
    START -->|"Keep my own loop, tmux,<br/>Hermes, or build a Spin"| P2
    START -->|"Keep my agent/model,<br/>add verifiable grounding"| P3

    subgraph Path1["Path 1 · Complete Workspace"]
        P1["Level 0–1 · Chat &amp; Guardrails<br/>kompile chat · Web Harness (:8081)<br/>.kompile/ · /memory · /enforcer · /judge"]
        P1B["Level 2 · Kourier (:8085)<br/>Shared Inbox · Calendar · Recurring Tasks<br/>Optional: Channels &amp; Encrypted Peers"]
        P1C["Level 3 · Branch by Use Case<br/>Graph Grounding · Coding Tools (:8084)<br/>Local Models (:8090) · Full Server (:8080)"]
        P1 --> P1B --> P1C
    end

    subgraph Path2["Path 2 · Build a Fork / Keep Your Harness"]
        P2["Pick the ONE primitive you need<br/>• Filtered MCP sidecar (Hermes / Claude / Codex / custom fork)<br/>• Headless CLI &amp; tmux primitives (peer --allow-models · resume-all · eval)<br/>• Vertical Spin or AOT Mobile Library (Krucible · Kronicle · Elthoria)"]
        P2B["Optional Escalation<br/>Kourier (:8085) read-only multi-CLI watcher<br/>or attach Path 3 Graph Grounding over MCP"]
        P2 --> P2B
    end

    subgraph Path3["Path 3 · Complementary Reasoning &amp; Grounding"]
        P3["3.1 · Folder-Local .kgraph<br/>kompile install local-runtime<br/>crawl_source · ask_graph_verify · ask_graph_explain"]
        P3B["3.2 · Visual Graph &amp; Ontologies<br/>kompile install contextual-intelligence (:8083)"]
        P3C["3.3 · Managed Multi-Source Crawls<br/>kompile install crawl-manager (:8082)"]
        P3 --> P3B --> P3C
    end
```

---

## Path 1: Complete Workspace (`Chat → Kourier → Use-Case Tracks`)

Use this path when you want Kompile as your primary local-first coding and operations workspace, escalating one layer at a time.

### Level 0: Start with Plain Chat (Terminal or Browser `:8081`)

Start with the lightweight default install (`cli-harness`). Zero background services, zero databases, zero eager model downloads.

```bash
# 1. Install the slim CLI + Web Harness
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash

# 2. Sign in to any provider you already use (Claude, Codex/OpenAI, Gemini/agy, Copilot, OpenRouter...)
kompile onboard

# 3. Open any folder and start chatting
cd /path/to/my-project
kompile chat            # Terminal REPL
# or open the multi-project browser workspace on http://localhost:8081:
kompile chat --web
```

**What you have at Level 0:**
- Interactive coding & research sessions persisted in `<project>/.kompile/` (see **[Projects](./projects.md)**).
- Seamless switching between terminal (`kompile chat`) and browser (`kompile chat --web` — see **[CLI vs. Web Harness](./cli-vs-web.md)**).
- Managed file editing, code search, and fail-closed LSP checks out of the box.

---

### Level 1: Stabilize Sessions with Memory, Guardrails & Subagents *(still zero extra installs)*

Before adding any companion apps, get leverage out of the harness primitives already built into `cli-harness`:

1. **Teach the folder once (`/memory`)**: Save build commands, repo conventions, and architectural decisions into `.kompile/memory/` so future chats and subagents don't re-discover them.
2. **Enforce rules mechanically (`/enforcer` & `/judge`)**: Turn recurring mistakes into pre-tool rules instead of repeating prompt warnings (see **[The Enforcer](../concepts/enforcer.md)** and **[The Judge](../concepts/judge.md)**).
3. **Keep frontier spend focused (`/subagent-config`)**: Pin fast, economical worker models for `task`, `multi_task`, and `quorum_task` while reserving your frontier model for planning (see **[Hands-On Guide to Subagents](./subagent-walkthrough.md)**).

> [!TIP]
> You don't have to edit JSON by hand — ask your chat agent in plain English (*"Cap subagents to 3 workers, save our test command to project memory, and preview the config changes first"*). See **[Customizing the Harness With an Agent](./customize-harness-with-agent.md)**.

---

### Level 2: Escalate from Interactive Chat to Async Operations with Kourier (`:8085`)

**The trigger:** You are no longer sitting in one chat waiting turn-by-turn. You want agents to:
- wake up on a schedule (morning digests, nightly test sweeps, recurring data pulls, follow-up reminders),
- run in the background without blocking your terminal, and
- surface **blocked** (needs approval/answer) or **concluded** sessions across one or more machines in a single inbox — with one-click jump back into the live Web Harness chat (`:8081`).

```bash
# 1. Install the Kourier companion app
kompile install kourier

# 2. Launch Kourier on http://localhost:8085 (use --daemon to keep it running in the background)
kompile web --app kourier --daemon
```

**What changes immediately when you add Kourier:**
- **Shared Inbox & Live Agent Event Cards:** Kourier tails active sessions (locally and across paired peers) and classifies them into **Active**, **Blocked** (`APPROVAL`, `QUESTION`, `STALLED`, `ERROR`, `COORDINATION_WAIT`), and **Concluded** cards. Triage them (`READ`, `ACKED`, `SNOOZED`, `ARCHIVED`) or reply directly into the session.
- **Calendar & Recurring Agent Tasks:** Every scheduled job runs a real persistent chat turn (`RUN_PROMPT`) — reusing a dedicated `kourier-<id>` session (or a chat you pick) so you can open the thread in Web Harness (`:8081`) anytime and keep talking in full context.
- **Agent-native scheduling via the `kourier` MCP tool:** Schedule work straight from chat:
  - *"Create a recurring Kourier task every weekday at 08:30 to check open PRs and failed tests and summarize blockers."* (`kourier action=create_recurring_task schedule="30 8 * * 1-5"`)
  - *"Remind me tomorrow at 09:00 to review the supplier pricing update."* (`kourier action=create_reminder`)
  - *"Show me the Kourier snapshot across all paired peers."* (`kourier action=snapshot peer="all"`)

**Optional Level 2 companions (add only if you need remote reach):**
- **Messaging Channels (`kompile auth channel login` or `/#/channels`):** Talk to your agents from **Email, Slack, Telegram, Discord, or WhatsApp**. Inbound messages launch a persistent running Web Harness chat with no forced timeout and reply immediately with a clickable link to watch or join live (see **[Connecting Channels Walkthrough](./channel-walkthroughs.md)**).
- **Encrypted Machine Pairing (`kompile peer`):** Pair a laptop, workstation, or GPU box over pinned TLS so Kourier aggregates events, schedules, and memories across all of them with no central cloud server (see **[Connecting Peers & Remote Storage](./peer-walkthroughs.md)**).

---

### Level 3: Branch by Use Case

Once Chat + Kourier are running smoothly, escalate **only along the track your workload actually hits**:

- **Need verifiable multi-hop answers over messy docs/tables?** → Jump to **[Path 3: Complementary Reasoning & Grounding](#path-3-add-complementary-reasoning-grounding)** (`local-runtime` → Contextual Intelligence `:8083` → Crawl Manager `:8082`).
- **Need a dedicated review workbench for parallel coding agents?** → Add **Coding Tools (`:8084`)**:
  ```bash
  kompile install coding-tools && kompile web --app coding-tools
  ```
  Gives you browser views over **Pull Requests**, **Staged Drafts** (`.kompile/drafts.git`), **Diff Index**, **Code Explorer**, **Builds**, and **Test Milestones** — paired cleanly with `kompile peer` across build/GPU boxes (see **[Coding Tools Overview](../coding/README.md)** and **[24/7 Software Factories](./software-factories.md)**).
- **Need offline inference, `.sdz` model conversion, or repeatable extraction pipelines?** → Add **Local Runtime**, **Model Staging (`:8090`)**, and **Pipeline Serving**:
  ```bash
  kompile install local-runtime && kompile local-models
  kompile install model-staging      # optional :8090 GGUF/ONNX/TF -> .sdz & OpenAI /v1 serving
  kompile install pipeline-serving   # optional isolated worker for `pipeline` MCP tool
  ```
  *(See **[Local Runtime Walkthrough](./local-runtime-walkthrough.md)**, **[Model Staging (`:8090`) Walkthrough](./model-staging-walkthrough.md)**, and **[Pipeline Serving Walkthrough](./pipeline-serving-walkthrough.md)**.)*
- **Need a centralized multi-user team server (`:8080`, `pgvector`, Neo4j, Vespa)?** → `curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash -s -- --variant full` (see **[Kompile Server Overview](../server/README.md)**).

---

## Path 2: Build a Fork (or Keep Your Own Harness)

Already love your own agent loop, fork **Hermes**, hop between **Claude Code / Codex / OpenCode / Antigravity**, or live inside **`tmux` + local models**? You do **not** have to switch to `kompile chat`. Treat Kompile as an **Apache-2.0 composable backend** and steal only the layers you don't want to maintain yourself.

### 2A. Harness-Hoppers & Custom Forks (Hermes, Claude Code, Codex, OpenCode, agy)

**The pain:** Every time you switch harnesses — or fork a lean agent loop like Hermes — you lose shared memory, searchable transcripts, workspace/ERP connectors, and deterministic grounding, or spend months rebuilding them.

**Plug Kompile in as a filtered MCP / ACP sidecar (zero UI lock-in):**

```bash
# Install the slim binary once (no background server required)
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash

# Expose Kompile tools to any MCP client (stdio or local HTTP):
kompile mcp-stdio --work-dir /path/to/my-project
# or HTTP:
kompile serve --port 8787
```

In **Hermes** (`~/.hermes/config.yaml`) or any MCP-capable fork, use `tools.include` to expose **only** the slices you want (for example memory, transcripts, and `.kgraph` verification) without bloating your prompt:

```yaml
mcp_servers:
  kompile:
    command: "kompile"
    args: ["mcp-stdio", "--work-dir", "/path/to/my-project"]
    tools:
      include:
        - "memory"
        - "semantic_memory"
        - "transcript_search"
        - "diff_index"
        - "ask_graph_*"
        - "crawl_source"
        - "peer"
```

- **Cross-harness continuity:** Search and import transcripts across 11+ external CLIs (`transcript_search`, `kompile resume-all`) while sharing `.kompile/memory/` across every tool you hop between.
- **Bidirectional ACP v1:** Connect custom agent loops cleanly over standard ACP (`kompile acp`).

*(Deep dives: **[Connecting Hermes Agent to Kompile](./hermes-memory-layer.md)** · **[Peer-Synced Recall & Local Search](../concepts/memory-layer-for-other-harnesses.md)** · **[Quickstarts by Audience](./quickstarts.md)** · **[ACP v1](../concepts/acp.md)**)*

### 2B. `tmux` & Local-Model Power Users (Keep Your Own Orchestration)

**The pain:** Juggling `llama.cpp`/vLLM + SSH tunnels between a laptop and a GPU workstation, babysitting background `tmux` panes, and testing whether a small local model actually holds up on your tasks.

Use Kompile's headless Unix primitives inside your existing `tmux` workflow — no web workspace required:

```bash
# 1. Lease local models & zero-copy search from your GPU workstation to your laptop over pinned mTLS (no SSH tunnels)
# On GPU box:
kompile peer listen --allow-models
# On laptop:
kompile peer pair <gpu-host-or-tailscale-name>

# 2. Run reproducible local benchmarks against your own models/harnesses
kompile eval --help

# 3. One-shot scriptable agent turns or window recovery inside tmux scripts
kompile exec "summarize failing tests in target/surefire-reports"
kompile resume-all

# 4. Optional: run Kourier (:8085) purely as a read-only watcher across your external CLI sessions
kompile install kourier && kompile web --app kourier --daemon
```

*(Deep dives: **[Connecting Peers & Remote Storage](./peer-walkthroughs.md)** · **[Running Evaluations (`kompile eval`)](../concepts/running-evals.md)** · **[Streaming & Headless CLI](../cli/streaming-and-headless.md)**)*

### 2C. Ship Your Own Vertical Harness (Kompile Spins & Embeddable Libraries)

Building a focused vertical product or custom internal harness? Kompile is designed to be forked, composed, and packaged as a standalone **Spin** — three completely different vertical products already ship on the exact same foundation:
- **[Krucible](/krucible/)** — plain-English analyst workbench for messy SKU/parts catalogs, spreadsheets, PDFs, and 11 read-only ERPs.
- **[Kronicle](/kronicle/)** — local-first personal brain, voice/note recorder, and emergent personal graph.
- **Elthoria** — standalone tabletop/narrative harness with its own isolated install root (`~/.elthoria`).

Package your own curated prompts, skills, tool filters, and optional models with `kompile.spin.yaml`, depend on `kompile-app-main` as a thin Maven library, or embed the ahead-of-time compiled native mobile harness on Android/iOS via the 14-function `kmh_*` C ABI.

*(Deep dives: **[Building a Kompile Spin](./spin-walkthrough.md)** · **[Spins CLI Reference](../cli/spins.md)** · **[Embeddable AOT Mobile Harness](../concepts/mobile-embeddable-harness.md)**)*

---

## Path 3: Add Complementary Reasoning & Grounding

Use this path when you **already have** chat, agents, or a RAG pipeline (frontier **or** small local models) and want to bolt on **deterministic multi-hop verification, fuzzy type schemas, and walkable proof traces** — without replacing your primary interface.

**The trigger:** Plain chat or chunk-based vector RAG starts failing because:
- the answer spans 3+ messy files (PDFs, CSVs, supplier sheets, policies, emails),
- different files disagree or use conflicting aliases / stale tags,
- items belong to overlapping or fuzzy categories, or
- you want a **small, fast, or local model** to answer reliably with **`SUPPORTED` / `REFUTED` / `UNKNOWN` verdicts and exact source citations** instead of guessing.

### Step 3.1 — Folder-Local `.kgraph` & Grounded Verification (`local-runtime`, zero servers)

```bash
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash
kompile install local-runtime
```

Expose the grounding tools to **any** agent (Kompile chat, Hermes, Claude Code, Codex, or your custom fork via `kompile mcp-stdio` / `kompile serve --port`) and follow the 4-step golden path:

1. **Ingest:** `crawl_source path="./docs/supplier-spec.pdf"` (or `crawl_documents` across a folder of PDFs, CSVs, Office docs, or Markdown — pass `dryRun=true` first to preview extraction without persisting). Writes a portable `.kgraph` container under `<project>/data/crawls/`.
2. **Discover predicates:** `knowledge_graph list_predicates` — inspect extracted relations and fact counts.
3. **Verify & query:** `ask_graph_verify atom="..."` returns `SUPPORTED`, `REFUTED`, or `UNKNOWN` with supporting and counter-evidence; `ask_graph_query` runs multi-hop pattern queries (`?x`).
4. **Inspect the proof:** `ask_graph_explain` / `graph_reason` returns a step-by-step derivation trace pointing back to exact source files and rows.

> [!TIP]
> **Want to verify the uplift on your own models before adopting it?** Run Kompile's native paired-arm benchmark (`kompile eval`) comparing plain RAG vs. `.kgraph` hybrid reasoning — see **[Running Evaluations (`kompile eval`)](../concepts/running-evals.md)** and **[118-Suite Graph & RAG Benchmarks](../concepts/graph-benchmarks.md)**.

### Step 3.2 — Visual Graph Explorer, Ontologies & Fact Sheets (`contextual-intelligence`, `:8083`)

**The trigger:** You want a browser workspace to visually inspect entities, resolve fuzzy/ambiguous types, edit OWL-RL ontologies and Fact Sheets, compare conflicting facts side-by-side, and test GraphRAG QA interactively:

```bash
kompile install contextual-intelligence
kompile web --app contextual-intelligence   # shorthand: kompile web --app ci
```

*(Deep dives: **[Contextual Intelligence (`:8083`) Walkthrough](./contextual-intelligence-walkthrough.md)** · **[Small Local Model + Graph Decision Support](./small-model-local-reasoning.md)** · **[Ontologies, Type Schemas & Fuzzy Types](../concepts/ontologies-and-type-schemas.md)** · **[Reasoning Traces & Explainability](../concepts/reasoning-traces.md)**)*

### Step 3.3 — Managed Multi-Source Ingestion & Shared Graph Authority (`crawl-manager`, `:8082`)

**The trigger:** One-off folder crawls aren't enough — you want recurring crawl pools pulling from Google Drive, Notion, Slack, Jira, Obsidian, ERP exports, or large document drops into a shared `:8096` graph-matrix authority that every agent and Contextual Intelligence workspace queries live:

```bash
kompile install crawl-manager
kompile web --app crawl-manager
```

*(Deep dives: **[Crawl Manager (`:8082`) Walkthrough](./crawl-manager-walkthrough.md)** · **[Crawling PDFs & Querying Knowledge Graphs](./pdf-crawl-graph-walkthrough.md)** · **[Data Wrangling & Messy Catalogs](./data-wrangling-and-logistics.md)**)*

---

## Quick Decision Matrix: When to Escalate (and When Not To)

Only add the next component when you actually hit its trigger:

| Current Pain Point / Trigger | Next Component to Add | Command | Don't Escalate Yet If… |
|---|---|---|---|
| *"I want a complete local-first chat & coding workspace."* | **Path 1 · CLI & Web Chat (`:8081`)** *(default)* | `kompile onboard && kompile chat --web` | You prefer keeping your existing CLI/fork (use **Path 2**) |
| *"I switch harnesses or fork Hermes/custom loops and keep losing memory/transcripts."* | **Path 2A · Filtered MCP Sidecar & Recall** *(included)* | `kompile mcp-stdio --work-dir .` (`tools.include`) | You already use Kompile as your main chat harness |
| *"I run `tmux` + local models on a GPU box and want zero-tunnel leasing & evals."* | **Path 2B · Headless Peer & Eval Primitives** *(included)* | `kompile peer listen --allow-models` / `kompile eval` | Everything runs on one single laptop with cloud APIs |
| *"I have multiple background agents, want scheduled recurring tasks/digests, or keep missing blocked sessions."* | **Level 2 · Kourier (`:8085`)** *(works for Path 1 & Path 2)* | `kompile install kourier && kompile web --app kourier --daemon` | One interactive terminal tab at a time is plenty |
| *"Plain chat or vector RAG misses multi-hop facts across PDFs/CSVs/policies or hallucinates."* | **Path 3.1 · Folder-Local `.kgraph` (`local-runtime`)** | `kompile install local-runtime` | Answers live in a single clean file or small repo |
| *"I need to visually inspect entities, resolve fuzzy types, edit ontologies/Fact Sheets, or audit proof traces."* | **Path 3.2 · Contextual Intelligence (`:8083`)** | `kompile install contextual-intelligence && kompile web --app ci` | MCP `ask_graph_verify` and `ask_graph_explain` are already enough |
| *"Multiple connectors (Drive, Slack, Jira, ERP, shared folders) need scheduled crawls feeding one shared graph."* | **Path 3.3 · Crawl Manager (`:8082`)** | `kompile install crawl-manager && kompile web --app crawl-manager` | Occasional local folder crawls are enough |
| *"Parallel coding agents produce lots of diffs, drafts, and test runs I want to review cleanly."* | **Coding Tools (`:8084`)** | `kompile install coding-tools && kompile web --app coding-tools` | Terminal `git diff` is sufficient |
| *"I want offline `.sdz` model conversion/quantization or repeatable OCR/extraction pipelines."* | **Model Staging (`:8090`) / Pipeline Serving** | `kompile install model-staging` / `kompile install pipeline-serving` | Default `local-runtime` or cloud APIs already cover you |
| *"A whole team needs a central `:8080` admin console and external DBs (`pgvector`, Neo4j, Vespa)."* | **Full Platform (`:8080`)** | `install.sh --variant full` | Local folders + encrypted `kompile peer` sync already cover your team |

---

## Checking Where You Are (and Stepping Back Down)

Every companion overlays cleanly onto your existing `~/.kompile` install, is discovered automatically by `kompile chat`, `kompile mcp-stdio`, and the Web Harness `:8081` header bar, and can be updated or removed independently without touching your projects or `.kgraph` files:

```bash
kompile list                       # See installed core distribution and companion overlays
kompile web status                 # See which companion web apps are running (:8081, :8082, :8083, :8084, :8085)
kompile update                     # Update core + installed companions together
kompile uninstall <component>      # Remove any companion you no longer need (e.g. kourier, coding-tools)
```

---

## Next Steps

- **[Quick Start](/getting-started/)** — 5-minute install and two-folder mental model (`~/.kompile/` and `<project>/.kompile/`)
- **[Modular Companion Apps Quickstart](./companion-modules.md)** — side-by-side table, ports, and automatic discovery rules for every companion
- **[Worked Examples & Test Cases](./worked-examples.md)** — concrete end-to-end runs across large SKU catalogs, invoice reconciliation, and 24/7 software factories
- **[118-Suite Graph & RAG Benchmarks](../concepts/graph-benchmarks.md)** — reproducible evaluation results across multi-hop, table, legal, medical, and memory suites
