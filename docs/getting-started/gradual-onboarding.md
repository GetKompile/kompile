---
title: Gradual Onboarding — Escalate One Component at a Time
description: A practical step-by-step progression through Kompile — start with plain Chat, add async scheduling and inbox triage with Kourier, and escalate by use case into Graph-Based Grounding, Coding Tools, or Local Models only when you actually need them.
---

# Gradual Onboarding: Escalate One Component at a Time

You do **not** need to install or learn every Kompile module on day one.

Kompile is built as an **incremental ladder**: start with a single folder and plain **Chat**, graduate to asynchronous multi-session operations with **Kourier** (and optional messaging Channels / Peers), and then **branch by use case** — moving into **Graph-Based Grounding** (`.kgraph` → Contextual Intelligence → Crawl Manager), **Coding Tools**, or **Local Models & Pipelines** only when a real bottleneck shows up.

Everything stays in `~/.kompile/` and `<project>/.kompile/`. You never have to throw away earlier state or migrate databases as you move up a rung.

---

## The Escalation Map

```mermaid
flowchart TD
    L0["Level 0 · Plain Chat<br/>kompile chat · Web Harness (:8081) · MCP"]
    L1["Level 1 · Memory, Guardrails & Subagents<br/>.kompile/ · /memory · /enforcer · /judge · task/multi_task"]
    L2["Level 2 · Async Ops & Scheduling: Kourier (:8085)<br/>kompile install kourier · Shared Inbox · Calendar · Recurring Tasks<br/>Optional: Channels (Slack/Email/Telegram) &amp; Encrypted Peers"]

    L0 --> L1 --> L2

    L2 -->|"Multi-hop questions,<br/>messy tables, conflicts"| G1
    L2 -->|"High-volume repos,<br/>PRs & parallel agents"| C1
    L2 -->|"Offline models, API cost,<br/>custom inference chains"| M1
    L2 -->|"Multi-user team server,<br/>pgvector / Neo4j / Vespa"| S1

    subgraph TrackA["Track A · Graph-Based Grounding"]
        G1["3A.1 · Folder-Local RAG &amp; .kgraph<br/>kompile install local-runtime<br/>crawl_source · ask_graph_verify · ask_graph_explain"]
        G2["3A.2 · Visual Graph Explorer &amp; Ontologies<br/>kompile install contextual-intelligence (:8083)"]
        G3["3A.3 · Managed Multi-Source Crawl Pool<br/>kompile install crawl-manager (:8082)"]
        G1 --> G2 --> G3
    end

    subgraph TrackB["Track B · Coding &amp; Software Delivery"]
        C1["3B · Coding Tools (:8084) &amp; Peers<br/>kompile install coding-tools<br/>Diff Index · Staged Drafts · Test Milestones · kompile peer"]
    end

    subgraph TrackC["Track C · Local Models &amp; Pipelines"]
        M1["3C.1 · Local Open-Weight Models<br/>kompile install local-runtime · kompile local-models"]
        M2["3C.2 · Model Staging (:8090) &amp; Pipelines<br/>kompile install model-staging · pipeline-serving"]
        M1 --> M2
    end

    subgraph TrackD["Track D · Shared Team Platform"]
        S1["3D · Full Platform (:8080)<br/>install.sh --variant full<br/>Admin Console · External DBs · Team Governance"]
    end
```

---

## Quick Decision Matrix: When to Escalate (and When Not To)

Only add the next component when you actually hit its trigger:

| Current Pain Point / Trigger | Next Component to Add | Command | Don't Escalate Yet If… |
|---|---|---|---|
| *"I just want to talk to an agent against a repo or folder."* | **Level 0: CLI & Web Chat (`:8081`)** *(included by default)* | `kompile onboard && kompile chat` (or `kompile chat --web`) | — (everyone starts here) |
| *"Agents keep repeating mistakes, forgetting project conventions, or burning tokens on big tasks."* | **Level 1: Memory, Enforcer, Judge & Subagents** *(built in, zero extra install)* | `/memory`, `/enforcer`, `/judge`, `/subagent-config` | You only run occasional one-off questions |
| *"I have multiple long-running agents, want scheduled recurring tasks/digests, or keep missing blocked agents across machines."* | **Level 2: Kourier (`:8085`)** *(+ optional Channels / Peers)* | `kompile install kourier && kompile web --app kourier` | One interactive chat tab at a time is plenty |
| *"Plain chat or vector search misses multi-hop facts across PDFs/CSVs/policies, mixes up overlapping types, or can't prove where an answer came from."* | **Track A.1: Folder-Local `.kgraph` (`local-runtime`)** | `kompile install local-runtime` | The answer lives in a single clean file or small repo |
| *"I need to visually inspect entities, resolve fuzzy/ambiguous types, edit ontologies/Fact Sheets, or let a small model answer with proof traces."* | **Track A.2: Contextual Intelligence (`:8083`)** | `kompile install contextual-intelligence && kompile web --app ci` | CLI/MCP `ask_graph_verify` and `ask_graph_explain` are already enough |
| *"Multiple connectors (Drive, Slack, Jira, ERP, shared folders) need scheduled crawls feeding a shared graph."* | **Track A.3: Crawl Manager (`:8082`)** | `kompile install crawl-manager && kompile web --app crawl-manager` | You only crawl local folders occasionally |
| *"My agents produce lots of diffs, staged drafts, and test runs across repos and I want a dedicated review UI."* | **Track B: Coding Tools (`:8084`)** | `kompile install coding-tools && kompile web --app coding-tools` | Terminal diffs and `git diff` are sufficient |
| *"I want offline inference, HuggingFace → `.sdz` conversion/quantization, or repeatable OCR/extraction pipelines."* | **Track C: Local Runtime + Model Staging (`:8090`) / Pipeline Serving** | `kompile install local-runtime` → `kompile install model-staging` | Cloud frontier APIs already fit your privacy and budget needs |
| *"A whole team needs a central `:8080` admin console and external databases (`pgvector`, Neo4j, Vespa)."* | **Track D: Full Platform (`:8080`)** | `install.sh --variant full` | Local folders + direct encrypted `kompile peer` sync already cover your team |

---

## Step-by-Step Progression: Chat → Kourier → Use-Case Track

### Level 0: Start with Plain Chat (Terminal, Browser, or Existing CLI)

Start with the lightweight default install (`cli-harness`). Zero background services, zero databases, zero companion overlays.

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

*(Already committed to Claude Code, Codex, Antigravity `agy`, or OpenCode? Keep using it and point `.mcp.json` at `kompile mcp-stdio --work-dir /path/to/my-project`, or see **[Quickstarts by Audience](./quickstarts.md)**.)*

**What you have at Level 0:**
- Interactive coding & research sessions persisted in `<project>/.kompile/` (see **[Projects](./projects.md)**).
- Seamless switching between terminal (`kompile chat`) and browser (`kompile chat --web` — see **[CLI vs. Web Harness](./cli-vs-web.md)**).
- Managed file editing, code search, and LSP checks out of the box.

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

That is exactly what **Kourier (`:8085`)** adds on top of Chat:

```bash
# 1. Install the Kourier companion app
kompile install kourier

# 2. Launch Kourier on http://localhost:8085 (use --daemon to keep it running in the background)
kompile web --app kourier --daemon
```

**What changes immediately when you add Kourier:**
- **Shared Inbox & Live Agent Event Cards:** Kourier tails active Kompile sessions (locally and across paired peers) and classifies them into **Active**, **Blocked** (`APPROVAL`, `QUESTION`, `STALLED`, `ERROR`, `COORDINATION_WAIT`), and **Concluded** cards. Triage them (`READ`, `ACKED`, `SNOOZED`, `ARCHIVED`) or reply directly into the session.
- **Calendar & Recurring Agent Tasks:** Every scheduled job runs a real persistent chat turn (`RUN_PROMPT`) — reusing a dedicated `kourier-<id>` session (or a chat you pick) so you can open the thread in Web Harness (`:8081`) anytime and keep talking in full context.
- **Agent-native scheduling via the `kourier` MCP tool:** You don't even have to leave chat to schedule work. Ask your agent directly:
  - *"Create a recurring Kourier task every weekday at 08:30 to check open PRs and failed tests and summarize blockers."* (`kourier action=create_recurring_task schedule="30 8 * * 1-5"`)
  - *"Remind me tomorrow at 09:00 to review the supplier pricing update."* (`kourier action=create_reminder`)
  - *"Show me the Kourier snapshot across all paired peers."* (`kourier action=snapshot peer="all"`)

**Optional Level 2 companions (add only if you need remote reach):**
- **Messaging Channels (`kompile auth channel login` or `/#/channels`):** Talk to your agents from **Email, Slack, Telegram, Discord, or WhatsApp**. Inbound messages spin up a persistent running Web Harness chat with no forced timeout and reply immediately with a clickable link to watch or join live (see **[Connecting Channels Walkthrough](./channel-walkthroughs.md)**).
- **Encrypted Machine Pairing (`kompile peer`):** Pair a laptop, workstation, or GPU box over pinned TLS so Kourier aggregates events, schedules, and memories across all of them with no central cloud server (see **[Connecting Peers & Remote Storage](./peer-walkthroughs.md)**).

---

### Level 3: Branch by Use Case

Once Chat + Kourier are running smoothly, escalate **only along the track your workload actually hits**.

#### Track A: Escalate into Graph-Based Grounding *(when plain search & RAG aren't enough)*

**The trigger:** Your interactive chats or scheduled Kourier jobs now touch messy real-world documents — PDFs, supplier spreadsheets, product/SKU catalogs, invoices, policy docs, or live connectors — and plain chat or chunk-based vector RAG starts failing:
- answers span 3+ files (multi-hop joins),
- different files use conflicting names or stale tags for the same entity,
- items belong to overlapping/fuzzy categories, or
- you need **verifiable verdicts (`SUPPORTED` / `REFUTED` / `UNKNOWN`) and inspectable proof traces** rather than best-guess summaries.

Move into graph-based grounding in **three gradual steps**:

##### Step 3A.1 — Folder-Local `.kgraph` & Grounded Verification (`local-runtime`)
Zero servers required. Add local embeddings, document loaders (18+ formats including OCR), and portable `.kgraph` reasoning right inside your project folder:

```bash
kompile install local-runtime
```

Now your existing Chat sessions and Kourier recurring tasks automatically gain the graph golden path:
1. **Ingest:** `crawl_source path="./docs/supplier-spec.pdf"` (or `crawl_documents` on a folder of PDFs/CSVs/Markdown) — extracts entities, relationships, and provenance into a portable `.kgraph` file under `<project>/data/crawls/`. *(Use `dryRun=true` first to preview extraction without persisting.)*
2. **Discover predicates:** `knowledge_graph list_predicates` — inspect extracted relation types and fact counts.
3. **Verify & query:** `ask_graph_verify atom="..."` returns `SUPPORTED`, `REFUTED`, or `UNKNOWN` with supporting and counter-evidence; `ask_graph_query` runs multi-hop pattern queries (`?x`).
4. **Inspect the proof:** `ask_graph_explain` / `graph_reason` returns a step-by-step derivation trace pointing back to exact source files and excerpts.

*(Deep dives: **[Crawling PDFs & Querying Knowledge Graphs](./pdf-crawl-graph-walkthrough.md)** · **[Knowledge Graphs & Grounded Reasoning](../concepts/graphs-and-reasoning.md)** · **[Hybrid Reasoning](../concepts/hybrid-reasoning.md)**)*

##### Step 3A.2 — Visual Graph Explorer, Ontologies & Fact Sheets (`contextual-intelligence`, `:8083`)
**The trigger:** You want a browser UI to visually explore the graph, define explicit ontologies / fuzzy type schemas, inspect conflicting facts side-by-side, attach or fork `.kgraph` Fact Sheets, and let smaller/cheaper models answer complex questions grounded in the graph:

```bash
kompile install contextual-intelligence
kompile web --app contextual-intelligence   # shorthand: kompile web --app ci
```

Open `http://localhost:8083` (or click the **Graphs** pill in the Web Harness `:8081` header bar).

*(Deep dives: **[Contextual Intelligence (`:8083`) Walkthrough](./contextual-intelligence-walkthrough.md)** · **[Small Local Model + Graph Decision Support](./small-model-local-reasoning.md)** · **[Ontologies, Type Schemas & Fuzzy Types](../concepts/ontologies-and-type-schemas.md)** · **[Reasoning Traces & Explainability](../concepts/reasoning-traces.md)**)*

##### Step 3A.3 — Managed Multi-Source Ingestion & Shared Graph Authority (`crawl-manager`, `:8082`)
**The trigger:** Manual folder crawls aren't enough — you want recurring crawl pools pulling from Google Drive, Notion, Slack, Jira, Obsidian, ERP exports, or large document drops into a shared `:8096` graph-matrix authority that every agent and Contextual Intelligence workspace queries live:

```bash
kompile install crawl-manager
kompile web --app crawl-manager
```

*(Deep dives: **[Crawl Manager (`:8082`) Walkthrough](./crawl-manager-walkthrough.md)** · **[Data Wrangling & Messy Catalogs](./data-wrangling-and-logistics.md)**)*

---

#### Track B: Escalate into Coding & 24/7 Software Delivery (`coding-tools`, `:8084`)

**The trigger:** You have parallel coding agents (or Kourier-scheduled build/test sweeps) producing diffs, staged drafts, and test runs across repositories, and you want a dedicated review workbench without cluttering chat:

```bash
kompile install coding-tools
kompile web --app coding-tools
```

Gives you browser views over **Pull Requests**, **Staged Drafts** (`.kompile/drafts.git`), **Diff Index** (agent-attributed edit history), **Code Explorer**, **Builds**, and **Test Milestones** — paired cleanly with `kompile peer` across developer laptops and GPU/CI boxes.

*(Deep dives: **[Coding Tools Overview](../coding/README.md)** · **[24/7 Software Factories](./software-factories.md)**)*

---

#### Track C: Escalate into Offline Local Models & Repeatable Pipelines (`local-runtime` → `model-staging` `:8090` → `pipeline-serving`)

**The trigger:** You want to cut frontier API bills by routing routine Kourier tasks or graph-grounded queries to small local models, run 100% air-gapped, convert/quantize models to `.sdz`, or serve repeatable multi-stage pipelines (OCR → chunk → embed → classify/extract):

```bash
# 1. Local open-weight inference & embeddings (zero server)
kompile install local-runtime
kompile local-models

# 2. Optional: standalone model download, conversion (GGUF/ONNX/TF -> .sdz), quantization & OpenAI /v1 serving (:8090)
kompile install model-staging

# 3. Optional: isolated worker for versioned Unified Pipelines (`pipeline` MCP tool)
kompile install pipeline-serving
```

*(Deep dives: **[Local Runtime Walkthrough](./local-runtime-walkthrough.md)** · **[Local Models Overview](../local-models/README.md)** · **[Model Staging (`:8090`) Walkthrough](./model-staging-walkthrough.md)** · **[Pipeline Serving Walkthrough](./pipeline-serving-walkthrough.md)**)*

---

#### Track D: Escalate to the Full Team Server (`kompile-server`, `:8080`)

**The trigger:** You need a centralized multi-user admin console (`:8080`), shared external storage backends (`pgvector`, Chroma, Vespa, Neo4j), or organization-wide governance beyond local folders and peer-to-peer sync:

```bash
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash -s -- --variant full
```

*(Deep dive: **[Kompile Server Overview](../server/README.md)**)*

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
- **[Building Support Bots With Channels](./support-bot-tutorials.md)** — combine Channels + `.kgraph` grounding into a read-only grounded support bot
