---
title: Gradual Onboarding — Workspace, Fork, or Complementary Grounding
description: Three ways into Kompile starting on a single machine with zero lock-in — use the easiest browser-first Complete Workspace (Web Harness :8081 -> Kourier :8085), Build a Fork / Keep Your Own Harness (MCP sidecar, tmux primitives, Spins, plus Step 2 multi-machine sync), or Add Complementary Reasoning & Grounding (.kgraph, ontologies, proof traces, and evals).
---

# Gradual Onboarding: Choose Your Path & Escalate One Component at a Time

You do **not** need to install every Kompile module, configure networking, or replace your current coding CLI or `tmux` workflow to get value on day one.

Every path below starts on **one machine** in plain `~/.kompile/` and `<project>/.kompile/` folders — and if you prefer clicking over memorizing flags or editing YAML, the **[Web Harness (`kompile chat --web` on `:8081`)](../concepts/web-harness.md)** gives you a local browser workspace where you can open projects, run Claude Code / Codex / OpenCode / Antigravity / local models side by side, configure channels & integrations, and start companion apps from the header bar.

---

## Pick Your Entry Path (All Start on One Machine)

| Entry Path | Best For | Start In 60 Seconds (Single Machine) | Natural Step 2 |
|---|---|---|---|
| **[Path 1 · Complete Workspace](#path-1-complete-workspace-web-or-cli-chat-kourier-use-case-tracks)** | Teams and solo builders who want the easiest all-in-one local workspace (**Web Harness `:8081`** or terminal `kompile chat`) with memory, guardrails, and scheduling | `kompile onboard && kompile chat --web` *(easiest visual start)* | Add **Kourier (`:8085`)** for async scheduling & inbox triage, then branch by use case |
| **[Path 2 · Build a Fork / Keep Your Harness](#path-2-build-a-fork-or-keep-your-own-harness)** | Harness-hoppers (Claude Code / Codex / OpenCode / agy), founders forking **Hermes** or custom loops, **`tmux` + local-model** users, and vertical **Spins** | `kompile chat --web` *(side-by-side CLIs in browser)* **or** `kompile mcp-stdio` (`tools.include`) / `kompile eval` / `kompile.spin.yaml` | **Add a second machine or phone** (`/#/sources` or `kompile peer pair` — sync memory/transcripts & lease GPU models with zero cloud SaaS) or add Kourier as a read-only watcher |
| **[Path 3 · Add Complementary Reasoning & Grounding](#path-3-add-complementary-reasoning-grounding)** | Anyone who already has an agent or model (frontier **or** small local) and needs verifiable `.kgraph` facts, fuzzy types, proof traces, and multi-hop QA | `kompile install local-runtime` → `crawl_source` → `ask_graph_verify` / `ask_graph_explain` | Add **Contextual Intelligence (`:8083`)** for visual graph/ontology editing and **Crawl Manager (`:8082`)** for scheduled connectors |

```mermaid
flowchart TD
    START["How do you want to start on your machine today?"]

    START -->|"Easiest all-in-one workspace<br/>(Web Harness :8081 or CLI)"| P1
    START -->|"Keep my own CLI, Hermes,<br/>tmux, or build a Spin"| P2
    START -->|"Keep my agent/model,<br/>add verifiable grounding"| P3

    subgraph Path1["Path 1 · Complete Workspace"]
        P1["Level 0–1 · Web Harness (:8081) or CLI Chat<br/>kompile chat --web · .kompile/ memory · /enforcer · /judge"]
        P1B["Level 2 · Kourier (:8085)<br/>Shared Inbox · Calendar · Recurring Tasks<br/>Optional: Channels &amp; Second Machine/Phone"]
        P1C["Level 3 · Branch by Use Case<br/>Graph Grounding · Coding Tools (:8084)<br/>Local Models (:8090) · Full Server (:8080)"]
        P1 --> P1B --> P1C
    end

    subgraph Path2["Path 2 · Build a Fork / Keep Your Harness"]
        P2["Step 1 · Single Machine (Zero Networking)<br/>• Web Harness (:8081) side-by-side CLIs &amp; /#/dashboard cost<br/>• Filtered MCP sidecar (Hermes / Claude / Codex / custom fork)<br/>• Headless tmux primitives (eval · exec · resume-all) or Spins"]
        P2B["Step 2 · Add a Second Machine or Phone<br/>/#/sources (Web UI) or kompile peer pair<br/>Sync memory &amp; transcripts · lease GPU models · Kourier watcher"]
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

## Path 1: Complete Workspace (`Web or CLI Chat → Kourier → Use-Case Tracks`)

Use this path when you want Kompile as your primary local-first coding and operations workspace, escalating one layer at a time.

### Level 0: Start with the Web Harness (`:8081`) — or Terminal Chat

Start with the lightweight default install (`cli-harness`). Zero background services, zero databases, zero eager model downloads.

```bash
# 1. Install the slim CLI + Web Harness
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash

# 2. Sign in to any provider you already use (Claude, Codex/OpenAI, Gemini/agy, Copilot, OpenRouter...)
kompile onboard

# 3. Launch the local browser workspace on http://localhost:8081 (easiest way to explore everything visually)
cd /path/to/my-project
kompile chat --web
# Prefer pure terminal? Run `kompile chat` against the exact same folder and sessions.
```

**Why most users start with `kompile chat --web` (`:8081`):**
- **Point-and-click setup with zero config files:** Switch projects, pick providers/models, browse imported sessions from Claude Code / Codex / OpenCode / Antigravity, inspect live **`/#/dashboard`** spend, open the embedded terminal, and configure **`/#/channels`** or **`/#/integrations`** visually (see **[The Web Harness](../concepts/web-harness.md)** and **[CLI vs. Web Harness](./cli-vs-web.md)**).
- **One-click companion discovery:** As you add companions later, the header bar automatically shows one-click **Start / Open** links for Kourier (`:8085`), Contextual Intelligence (`:8083`), and Coding Tools (`:8084`).
- **Same local state as the CLI:** Everything lives in `<project>/.kompile/` (see **[Projects](./projects.md)**), so you can jump between browser and terminal anytime.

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
- surface **blocked** (needs approval/answer) or **concluded** sessions in a single inbox — with one-click jump back into the live Web Harness chat (`:8081`).

```bash
# 1. Install the Kourier companion app
kompile install kourier

# 2. Launch Kourier on http://localhost:8085 (use --daemon to keep it running in the background)
kompile web --app kourier --daemon
```

**What changes immediately when you add Kourier:**
- **Shared Inbox & Live Agent Event Cards:** Kourier tails active sessions and classifies them into **Active**, **Blocked** (`APPROVAL`, `QUESTION`, `STALLED`, `ERROR`, `COORDINATION_WAIT`), and **Concluded** cards. Triage them (`READ`, `ACKED`, `SNOOZED`, `ARCHIVED`) or reply directly into the session.
- **Calendar & Recurring Agent Tasks:** Every scheduled job runs a real persistent chat turn (`RUN_PROMPT`) — reusing a dedicated `kourier-<id>` session (or a chat you pick) so you can open the thread in Web Harness (`:8081`) anytime and keep talking in full context.
- **Agent-native scheduling via the `kourier` MCP tool:** Schedule work straight from chat:
  - *"Create a recurring Kourier task every weekday at 08:30 to check open PRs and failed tests and summarize blockers."* (`kourier action=create_recurring_task schedule="30 8 * * 1-5"`)
  - *"Remind me tomorrow at 09:00 to review the supplier pricing update."* (`kourier action=create_reminder`)
  - *"Show me the Kourier snapshot across all hosts."* (`kourier action=snapshot peer="all"`)

**Optional Level 2 companions (add only when you need remote reach):**
- **Messaging Channels (`/#/channels` in Web Harness or `kompile auth channel login`):** Talk to your agents from **Email, Slack, Telegram, Discord, or WhatsApp**. Inbound messages launch a persistent running Web Harness chat with no forced timeout and reply immediately with a clickable link to watch or join live (see **[Connecting Channels Walkthrough](./channel-walkthroughs.md)**).
- **Add a Second Machine or Phone (`/#/sources` in Web Harness or `kompile peer pair`):** Once you work across a laptop + desktop/GPU box/phone, pair them directly over LAN or Tailscale so Kourier aggregates events, schedules, and memories across all of them with no cloud server (see **[Connecting Peers & Remote Storage](./peer-walkthroughs.md)**).

---

### Level 3: Branch by Use Case

Once Chat + Kourier are running smoothly, escalate **only along the track your workload actually hits**:

- **Need verifiable multi-hop answers over messy docs/tables?** → Jump to **[Path 3: Complementary Reasoning & Grounding](#path-3-add-complementary-reasoning-grounding)** (`local-runtime` → Contextual Intelligence `:8083` → Crawl Manager `:8082`).
- **Need a dedicated review workbench for parallel coding agents?** → Add **Coding Tools (`:8084`)**:
  ```bash
  kompile install coding-tools && kompile web --app coding-tools
  ```
  Gives you browser views over **Pull Requests**, **Staged Drafts** (`.kompile/drafts.git`), **Diff Index**, **Code Explorer**, **Builds**, and **Test Milestones** (see **[Coding Tools Overview](../coding/README.md)** and **[24/7 Software Factories](./software-factories.md)**).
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

Already love your own agent loop, fork **Hermes**, hop between **Claude Code / Codex / OpenCode / Antigravity**, or live inside **`tmux` + local models**? You do **not** have to switch to `kompile chat`. Start on **one machine** with zero lock-in — using either the **Web Harness** as a visual multi-CLI hub or pure headless **MCP / CLI primitives** — and only add multi-machine sync in Step 2 once you need it.

### Step 1 (Single Machine): Keep Your Harness, Stop Rebuilding the Hard 90%

Pick whichever style fits how you work:

#### 2A. Easiest for Harness-Hoppers — Visual Hub (`kompile chat --web`) or Filtered MCP Sidecar
- **Want zero YAML/config?** Run `kompile chat --web` (`http://localhost:8081`). Open sessions from **Claude Code, Codex, OpenCode, Antigravity, or local models** side by side in one browser tab, search imported transcripts across all of them, and watch real-time spend in **`/#/dashboard`** — without giving up any external CLI.
- **Want pure MCP inside Hermes or your own fork?** Expose **only** the slices you want (memory, transcripts, diff history, `.kgraph`) via `kompile mcp-stdio` or `kompile serve --port 8787` using `tools.include`:

```yaml
# Example: ~/.hermes/config.yaml (or any MCP-capable fork)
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
```

- **Cross-harness continuity:** Every CLI you hop between reads the same `.kompile/memory/` and searchable history (`transcript_search`, `kompile resume-all`). Custom loops can also speak bidirectional **ACP v1** (`kompile acp`).

*(Deep dives: **[Connecting Hermes Agent to Kompile](./hermes-memory-layer.md)** · **[Peer-Synced Recall & Local Search](../concepts/memory-layer-for-other-harnesses.md)** · **[Quickstarts by Audience](./quickstarts.md)** · **[ACP v1](../concepts/acp.md)**)*

#### 2B. `tmux` & Local-Model Power Users (Keep Your Own Orchestration)
Drop Kompile's headless Unix primitives directly into your existing `tmux` panes and shell scripts — no web UI required:

```bash
# 1. Run reproducible local benchmarks against your own models/harnesses
kompile eval --help

# 2. One-shot scriptable agent turns or crashed-window recovery across CLIs
kompile exec "summarize failing tests in target/surefire-reports"
kompile resume-all

# 3. Optional: add Kourier (:8085) purely as a read-only watcher across your external CLI sessions
kompile install kourier && kompile web --app kourier --daemon
```

*(Deep dives: **[Running Evaluations (`kompile eval`)](../concepts/running-evals.md)** · **[Streaming & Headless CLI](../cli/streaming-and-headless.md)**)*

#### 2C. Ship Your Own Vertical Harness (Kompile Spins & Embeddable Libraries)
Building a focused vertical product or custom internal harness? Kompile is designed to be forked, composed, and packaged as a standalone **Spin** — three completely different vertical products already ship on the exact same core:
- **[Krucible](/krucible/)** — plain-English analyst workbench for messy SKU/parts catalogs, spreadsheets, PDFs, and 11 read-only ERPs.
- **[Kronicle](/kronicle/)** — local-first personal brain, voice/note recorder, and emergent personal graph.
- **Elthoria** — standalone tabletop/narrative harness with its own isolated install root (`~/.elthoria`).

Package your own curated prompts, skills, tool filters, and optional models with `kompile.spin.yaml`, depend on `kompile-app-main` as a thin Maven library, or embed the ahead-of-time compiled native mobile harness on Android/iOS via the 14-function `kmh_*` C ABI.

*(Deep dives: **[Building a Kompile Spin](./spin-walkthrough.md)** · **[Spins CLI Reference](../cli/spins.md)** · **[Embeddable AOT Mobile Harness](../concepts/mobile-embeddable-harness.md)**)*

---

### Step 2 (When You Add a Second Machine or Phone): Sync Across Devices Without a Cloud SaaS

**The trigger:** Once your memory, transcripts, and local models work cleanly across every CLI on your laptop, the next annoyance hits when you sit down at a **desktop GPU box, build server, or phone** and want the exact same context — without uploading private code to a cloud memory vendor or nursing SSH tunnels.

Pair two machines directly over LAN or Tailscale (pinned mutual TLS, zero central relay):

- **Easiest way (Web Harness):** Open **`http://localhost:8081/#/sources`** → **Peers** tab to pair a second machine or phone, inspect remote sessions/models, and sync memory with a few clicks.
- **Terminal / `tmux` way:**
  ```bash
  # On your GPU box / second machine (add --allow-models to lease its local models to your laptop):
  kompile peer listen --allow-models

  # On your laptop:
  kompile peer pair <gpu-host-or-tailscale-name>
  ```

Now every harness on your laptop can search remote memories and transcripts (`include_peers=true`), lease local models from your GPU box, and let **Kourier (`:8085`)** watch active/blocked sessions across all paired devices.

*(Deep dive: **[Multiplayer Overview (Shared Context & Peer Task Dispatch)](../concepts/multiplayer.md)** · **[Connecting Peers & Remote Storage Walkthrough](./peer-walkthroughs.md)** · **[Peers & Sources](../concepts/peers-and-sources.md)**)*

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

Expose the grounding tools to **any** agent (Web Harness, CLI chat, Hermes, Claude Code, Codex, or your custom fork via `kompile mcp-stdio` / `kompile serve --port`) and follow the 4-step golden path:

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

| Current Pain Point / Trigger | Next Component to Add | Command / UI | Don't Escalate Yet If… |
|---|---|---|---|
| *"I want the easiest local workspace for chat, cost tracking, and multiple projects."* | **Path 1 · Web Harness (`:8081`)** *(default)* | `kompile onboard && kompile chat --web` | You only want a headless CLI or MCP sidecar |
| *"I switch harnesses or fork Hermes/custom loops and keep losing memory/transcripts."* | **Path 2 (Step 1) · Web Hub or Filtered MCP Sidecar** *(included)* | `kompile chat --web` or `kompile mcp-stdio --work-dir .` | You already run a single Kompile workspace |
| *"Now I also work on a second machine (GPU box / build server) or phone."* | **Path 2 (Step 2) · Device Sync & Model Leasing** *(included)* | **`/#/sources` → Peers** or `kompile peer pair` | Everything stays on one single laptop |
| *"I have multiple background agents, want scheduled recurring tasks/digests, or keep missing blocked sessions."* | **Level 2 · Kourier (`:8085`)** *(works for Path 1 & Path 2)* | `kompile install kourier && kompile web --app kourier --daemon` | One interactive session at a time is plenty |
| *"Plain chat or vector RAG misses multi-hop facts across PDFs/CSVs/policies or hallucinates."* | **Path 3.1 · Folder-Local `.kgraph` (`local-runtime`)** | `kompile install local-runtime` | Answers live in a single clean file or small repo |
| *"I need to visually inspect entities, resolve fuzzy types, edit ontologies/Fact Sheets, or audit proof traces."* | **Path 3.2 · Contextual Intelligence (`:8083`)** | `kompile install contextual-intelligence && kompile web --app ci` | MCP `ask_graph_verify` and `ask_graph_explain` are already enough |
| *"Multiple connectors (Drive, Slack, Jira, ERP, shared folders) need scheduled crawls feeding one shared graph."* | **Path 3.3 · Crawl Manager (`:8082`)** | `kompile install crawl-manager && kompile web --app crawl-manager` | Occasional local folder crawls are enough |
| *"Parallel coding agents produce lots of diffs, drafts, and test runs I want to review cleanly."* | **Coding Tools (`:8084`)** | `kompile install coding-tools && kompile web --app coding-tools` | Terminal `git diff` is sufficient |
| *"I want offline `.sdz` model conversion/quantization or repeatable OCR/extraction pipelines."* | **Model Staging (`:8090`) / Pipeline Serving** | `kompile install model-staging` / `kompile install pipeline-serving` | Default `local-runtime` or cloud APIs already cover you |
| *"A whole team needs a central `:8080` admin console and external DBs (`pgvector`, Neo4j, Vespa)."* | **Full Platform (`:8080`)** | `install.sh --variant full` | Local folders + direct device pairing already cover your team |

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

- **[The Web Harness (`:8081`)](../concepts/web-harness.md)** — visual tour of the local browser workspace (multi-project chat, side-by-side external CLIs, cost dashboard, channels, integrations, and peers)
- **[Quick Start](/getting-started/)** — 5-minute install and two-folder mental model (`~/.kompile/` and `<project>/.kompile/`)
- **[Modular Companion Apps Quickstart](./companion-modules.md)** — side-by-side table, ports, and automatic discovery rules for every companion
- **[118-Suite Graph & RAG Benchmarks](../concepts/graph-benchmarks.md)** — reproducible evaluation results across multi-hop, table, legal, medical, and memory suites
