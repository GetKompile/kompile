---
layout: home
title: Kompile | Standardize How You Operate AI Agent Fleets at Scale
titleTemplate: false
description: One local-first harness to govern and run frontier and local agents across grounded knowledge work & research, data collection, coding, and local model execution.

hero:
  name: Kompile
  text: Standardize How You Operate AI Agent Fleets at Scale
  tagline: One local-first harness to govern and run frontier and local agents across grounded knowledge & research, data collection, coding, and local model execution.
  image:
    light: /images/logo/kompile-logo-blue.svg
    dark: /images/logo/kompile-logo-white.svg
    alt: Kompile Logo
  actions:
    - theme: brand
      text: Get Started Free
      link: /getting-started/
    - theme: alt
      text: Choose Your Path (Workspace · Fork · Grounding)
      link: /getting-started/gradual-onboarding
    - theme: alt
      text: Small Models + Graph Reasoning
      link: /getting-started/small-model-local-reasoning

features:
  - title: Grounded Knowledge Work & Research
    details: Turn messy files into portable knowledge graphs (.kgraph) with explicit ontologies, fuzzy type schemas, hybrid reasoning (SUPPORTED / REFUTED / UNKNOWN), and walkable reasoning traces — plus Contextual Intelligence (:8083) and Krucible.
    link: /concepts/hybrid-reasoning
    linkText: Explore hybrid reasoning
  - title: Data Collection & Ingestion
    details: Crawl 18+ local formats (digital & scanned PDFs via OCR, spreadsheets, CSVs, policies) plus encrypted workspace and ERP connectors into Fact Sheets with deterministic table extraction and Crawl Manager (:8082).
    link: /getting-started/pdf-crawl-graph-walkthrough
    linkText: Crawling & ingestion guide
  - title: Coding & Software Delivery
    details: Keep Claude Code, Codex, OpenCode, Hermes, or Antigravity — or run Kompile's own agent loop — with Code Index & Code Graph, file locks, isolated staged Drafts, fail-closed LSP checks, Test Milestones, and Coding Tools (:8084).
    link: /coding/
    linkText: Explore Coding Tools
  - title: Local Model Execution
    details: Run small open-weight models, dense embeddings, vision OCR, and graph reasoning locally via local-runtime. Pair a frontier orchestrator with small local models to cut API spend, or run 100% offline with Model Staging (:8090).
    link: /getting-started/small-model-local-reasoning
    linkText: Local models + graph overview
  - title: Mechanical Guardrails & Fleet Governance
    details: Standardize how every agent behaves at scale with pre-tool Enforcer rules, evidence-backed Judge checks, subagent model caps, automatic failover, out-of-band log paging, and quota alarms.
    link: /concepts/opinionated-harness
    linkText: How mechanical rails work
  - title: Shared Recall & Multi-Machine Scale
    details: Store memories, transcripts, edit history, rules, and graphs in plain .kompile folders on your own disk — searchable across agents and synced across your machines over encrypted peers or S3/R2 without cloud SaaS lock-in.
    link: /concepts/memory-layer-for-other-harnesses
    linkText: Shared recall & federation
---

<InstallWidget />

<div class="vp-doc" style="max-width: 820px; margin: 0 auto 48px;">

<p style="text-align: center; font-size: 0.92rem; opacity: 0.85; margin: -8px 0 36px;">
  <strong>Apache-2.0 Open Source</strong> · <strong>Local-First on Your Hardware</strong> · <strong>Frontier Orchestrators + Small Local Models</strong> · Works with <strong>Claude Code</strong>, <strong>Codex</strong>, <strong>OpenCode</strong>, <strong>Hermes</strong> &amp; <strong>Antigravity</strong>
</p>

## Standardize fleet operations before scaling up

Running one agent in a terminal is easy. Running **fleets of agents across research, data collection, codebases, and local models** usually collapses into scattered CLIs, ad-hoc scripts, runaway token spend, conflicting edits, and unverified answers.

Kompile gives your entire fleet **one local-first operating standard** on your own hardware:

```text
  One Kompile Harness (CLI · Web Workspace :8081 · MCP · ACP)
      │
      ├──► Shared Governance & Recall
      │    • Plain .kompile/ rules, typed memories, transcripts & provenance
      │    • Mechanical Enforcer, Judge, subagent caps, failover & quota alarms
      │    • Scales across your machines via direct encrypted peers or S3/R2
      │
      └──► Four Core Fleet Workloads
           ├── 1. Grounded Knowledge Work & Research   (.kgraph · Ontologies · Hybrid Reasoning · :8083)
           ├── 2. Data Collection & Ingestion          (18+ Formats · OCR · Tables · Connectors · :8082)
           ├── 3. Coding & Software Delivery           (Code Graph · Drafts · LSP · Milestones · :8084)
           └── 4. Local Model Execution                (local-runtime · Small Local Models · Staging :8090)
```

- **Flexible orchestration across model tiers:** Pair a **frontier orchestrator** for planning, crawl supervision, and schema design with **small local or economical worker models** for bulk extraction, routine subtasks, and daily graph-backed queries — or switch models mid-session (`/model`) without losing state.
- **Mechanical guardrails instead of wishful prompting:** Cheaper and busy models ignore prompt advice once context gets noisy. Kompile enforces project rules, file locks, subagent budgets, dry-run previews, and verification gates mechanically inside every tool call.
- **One portable state layer across agents and machines:** Every agent connected to Kompile reads and writes the same plain `.kompile/` workspace, eliminating single-machine scratchpads and third-party cloud memory vendors.

**Next step:** **[Gradual Onboarding (Chat → Kourier → Graphs) →](/getting-started/gradual-onboarding)** · **[Harness Overview →](/concepts/harness)** · **[How Mechanical Rails Work →](/concepts/opinionated-harness)** · **[Cost & Quota Controls →](/concepts/cost-estimation)**

---

## Four core workloads, one harness

### 1. Grounded knowledge work & research (graphs, ontologies & hybrid reasoning)
Plain vector search breaks down when an answer spans multiple documents, involves overlapping categories, or hinges on conflicting sources. Kompile turns messy files into portable **knowledge graphs (`.kgraph`)** with explicit **ontologies and fuzzy type schemas**, then delegates verification and math to **hybrid neuro-symbolic reasoning engines**:

- **Explicit three-valued verdicts:** Deductive logic, OWL-RL ontologies, and truth maintenance return **`SUPPORTED`**, **`REFUTED`**, or **`UNKNOWN`** — forcing clean abstention when evidence is missing instead of confident guessing.
- **Uncertainty, contradictions, and what-if math:** Combines Probabilistic Soft Logic (PSL), Bayesian/MEBN networks, Subjective Logic opinions $(b, d, u, a)$, dialectical argumentation (QBAF) for conflicting sources, and deterministic quantitative modeling.
- **Walkable reasoning traces & gap analysis:** Every verdict produces an inspectable proof tree citing exact sources, rules, and rebuttals — and when a claim is `UNKNOWN`, gap analysis names the exact missing facts needed to resolve it.
- **Visual decision workbenches:** Launch **[Contextual Intelligence (`:8083`)](/getting-started/contextual-intelligence-walkthrough)** to explore graphs, filter ambiguous/conflicted records, and edit facts or rules — or use **[Krucible](/krucible/)** for a dedicated plain-English analyst harness.

![Kompile Contextual Intelligence Knowledge Graph Explorer](/images/sub-apps/ci-explore.png)

**Next step:** **[Explore Hybrid Reasoning →](/concepts/hybrid-reasoning)** · **[Reasoning Traces & Explainability →](/concepts/reasoning-traces)** · **[Ontologies & Fuzzy Types →](/concepts/ontologies-and-type-schemas)** · **[118-Suite Benchmarks →](/concepts/graph-benchmarks)**

---

### 2. Data collection & ingestion (crawling, OCR, tables & connectors)
Before agents can research or decide, they need clean, structured data from wherever your files live — without leaking raw API tokens into agent prompts:

- **18+ local formats with automatic routing:** Ingest digital PDFs, scanned PDFs (via automatic local vision OCR), Excel workbooks, CSVs, Office docs, Markdown, and emails with header-preserving chunking and dry-run previews before saving.
- **Zero-LLM deterministic table projection:** Spreadsheets and tables project directly into structured table and row graph entities in seconds so agents compute exact counts, sums, and filtered rollups deterministically instead of miscounting raw text.
- **Scoped Fact Sheets & live connectors:** Organize sources into domain-scoped **[Fact Sheets](/concepts/fact-sheets)** and pull from Google, Microsoft, Notion, Obsidian, Slack, Discord, Jira, Confluence, and 11 read-only ERPs behind encrypted local credentials.
- **Scheduled team crawls:** Add **[Crawl Manager (`:8082`)](/getting-started/crawl-manager-walkthrough)** when you need recurring crawl pools, job scheduling, and shared team indices.

![Kompile Crawl Manager New Crawl configuration wizard](/images/sub-apps/crawl-manager-new-crawl.png)

**Next step:** **[Crawling PDFs & Knowledge Graphs →](/getting-started/pdf-crawl-graph-walkthrough)** · **[Data Wrangling & Messy Catalogs →](/getting-started/data-wrangling-and-logistics)** · **[Fact Sheets →](/concepts/fact-sheets)** · **[Integrations →](/concepts/integrations)**

---

### 3. Coding & software delivery (multi-agent codebases at scale)
Keep the coding CLIs your team already runs — **Claude Code, Codex, OpenCode, Hermes, or Antigravity** — or use Kompile's own agent loop across multiple repos and machines under one disciplined engineering workflow:

- **Multi-step code reasoning:** A built-in **Code Index**, **Code Graph**, and language-server intelligence (`lsp`) let frontier and smaller models trace symbol definitions, callers, and dependency paths before editing instead of grepping blindly.
- **Safe concurrent edits:** File edit locks prevent agents from clobbering each other, while isolated staged **Drafts** keep multi-file changes off your working tree until they pass review.
- **Mechanical verification & PR review:** Pre-tool **Enforcer** rules block banned commands, fail-closed **LSP checks** verify every touched file, **Test Milestones** track pass/fail baselines, and **[Coding Tools (`:8084`)](/coding/)** provides a dedicated browser UI for diffs, Drafts, and build provenance.
- **Zero quota waste on raw logs:** Oversized build and test outputs are cached out-of-band as paged handles so agents pull only the error lines instead of burning context and rate limits.

![Kompile Coding Tools Pull Requests and Conversation Reviews](/images/sub-apps/coding-tools-reviews.png)

**Next step:** **[Explore Coding Tools (:8084) →](/coding/)** · **[24/7 Software Factories →](/getting-started/software-factories)** · **[Quickstarts for Claude, Codex, OpenCode & Hermes →](/getting-started/quickstarts)**

---

### 4. Local model execution (`local-runtime` & Model Staging)
Run open-weight models directly on your own hardware — with no mandatory cloud proxy and no separate inference stack to wire up by hand:

- **One add-on for offline AI (`local-runtime`):** Adds local open-weight chat models, dense local embeddings, vision OCR, offline document crawling, and local `.kgraph` reasoning with a shared warm serving pool that avoids loading duplicate copies into memory.
- **Frontier orchestration + local execution:** Use a frontier model to supervise complex crawls and schema refinement while delegating bulk local extraction and everyday graph-backed queries to a small local model — or run 100% offline end-to-end.
- **Dedicated model lifecycle (`:8090`):** Add **[Model Staging](/getting-started/model-staging-walkthrough)** when you want a browser catalog for downloading, converting, optimizing, fine-tuning, and serving local models.

![Kompile Web Harness Models and Post-Training Studio](/images/web-harness/models.png)

**Next step:** **[Complete Overview: Small Local Models + Graphs + Reasoning →](/getting-started/small-model-local-reasoning)** · **[Local Models & `local-runtime` →](/local-models/)** · **[Local Runtime Walkthrough →](/getting-started/local-runtime-walkthrough)**

---

## Start light — three ways in, all starting on one machine

You do **not** need the full stack on day one — and you do **not** have to configure networking or give up your current harness. Start on one machine (the **[Web Harness on `:8081`](/concepts/web-harness)** is the easiest point-and-click way to begin), then add companions or a second machine only when a real bottleneck shows up:

| Entry Path | Who It’s For | Start In 60 Seconds (Single Machine) |
| --- | --- | --- |
| **[1. Complete Workspace](/getting-started/gradual-onboarding#path-1-complete-workspace-web-or-cli-chat-kourier-use-case-tracks)** | Teams & solo builders who want the easiest local browser workspace (**Web Harness `:8081`**) or CLI with built-in guardrails, **Kourier (`:8085`)** async scheduling/inbox, and one-click companion apps | `kompile onboard && kompile chat --web` → `kompile install kourier` |
| **[2. Build a Fork / Keep Your Harness](/getting-started/gradual-onboarding#path-2-build-a-fork-or-keep-your-own-harness)** | Harness-hoppers (Claude Code / Codex / OpenCode / agy), founders forking **Hermes** or custom loops, **`tmux` + local-model** users, and vertical **Spins** (`Krucible`, `Kronicle`, `Elthoria`) | `kompile chat --web` *(side-by-side CLIs)* or `kompile mcp-stdio` (`tools.include`) / `kompile eval` *(Step 2: add a second machine/phone via `/#/sources` or `kompile peer pair`)* |
| **[3. Add Complementary Reasoning & Grounding](/getting-started/gradual-onboarding#path-3-add-complementary-reasoning-grounding)** | Anyone with an existing agent or small local model who needs deterministic `.kgraph` verification (`SUPPORTED` / `REFUTED` / `UNKNOWN`), fuzzy types, and walkable proof traces | `kompile install local-runtime` → `crawl_source` → `ask_graph_verify` / `ask_graph_explain` (optional `:8083` / `:8082`) |

```text
  Path 1 · Complete Workspace      Web Harness (:8081) or CLI → Guardrails → Kourier (:8085) → Branch by Use Case
  Path 2 · Fork / Keep Harness     Step 1 (1 machine): Web Hub / Filtered MCP / tmux Evals / Spins
                                   Step 2 (2+ devices): /#/sources or kompile peer pair (sync memory + lease GPU models)
  Path 3 · Complementary Grounding Any Agent or Local Model ──► local-runtime (.kgraph) → Contextual Intelligence (:8083) → Crawl Manager (:8082)
```

![Kompile Web Harness multi-project workspace](/images/web-harness/workspace-landing.png)

```bash
# Base install (Apache-2.0, lightweight, single-machine, zero background servers)
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash

# Path 1 (Complete Workspace — easiest visual start): Web Harness (:8081) -> Kourier (:8085)
kompile onboard && kompile chat --web
kompile install kourier && kompile web --app kourier --daemon

# Path 2 (Keep Your Harness / Fork): filtered MCP sidecar on one machine (Step 2: add a 2nd machine in /#/sources or `kompile peer pair`)
kompile mcp-stdio --work-dir /path/to/my-project

# Path 3 (Complementary Reasoning & Grounding): folder-local .kgraph + optional visual Graph Explorer
kompile install local-runtime                   # .kgraph, OCR & hybrid reasoning (SUPPORTED / REFUTED / UNKNOWN)
kompile install contextual-intelligence         # optional :8083 visual Graph Explorer, Fact Sheets & ontologies
```

| Escalation Step | Surface | What it gives you | Install |
| --- | --- | --- | --- |
| **Level 0–1** | **CLI & Web Harness** *(default)* | Terminal and multi-project browser workspace (`:8081`), Enforcer & Judge guardrails, subagent governance, shared `.kompile/` memory/recall, Code Index/LSP, MCP/ACP, Channels, and encrypted multi-machine sync. | Included with base install |
| **Level 2** | **Kourier (`:8085`)** | Multi-peer scheduling, calendar reminders, recurring headless agent tasks (`kourier` MCP tool), blocked & concluded agent event cards, shared inbox triage, and one-click jump into persistent `:8081` chats. | `kompile install kourier` |
| **Track A.1** | **Local Runtime (`local-runtime`)** | Folder-local `.kgraph` hybrid reasoning (`ask_graph_verify` / `ask_graph_explain`), scanned-PDF OCR, offline crawling across 18+ formats, dense embeddings, and local open-weight models. | `kompile install local-runtime` |
| **Track A.2** | **Contextual Intelligence (`:8083`)** | Visual Graph Explorer, `.kgraph` fuzzy-type & conflict inspector, Fact Sheets, ontology editor, and interactive reasoning traces. | `kompile install contextual-intelligence` |
| **Track A.3** | **Crawl Manager (`:8082`)** | Scheduled team crawl pools, job monitoring, and managed multi-source connector indexing feeding a shared `:8096` graph authority. | `kompile install crawl-manager` |
| **Track B** | **Coding Tools (`:8084`)** | Dedicated browser review UI for agent diffs, isolated staged Drafts, Code Index, build provenance, and Test Milestones. | `kompile install coding-tools` |
| **Track C** | **Model Staging (`:8090`)** | Browser catalog for model downloads, format conversion (`GGUF`/`ONNX`/`TF` → `.sdz`), optimization, fine-tuning, and local serving. | `kompile install model-staging` |

> [!TIP]
> **Looking for a purpose-built spin?** Use **[Krucible](/krucible/)** for messy product catalogs, SKU/parts lists, spreadsheets, and operational decision support, or **[Kronicle](/kronicle/)** for a lightweight personal brain and voice/note recorder built on the same open-source foundation.

**Next step:** **[Follow the Gradual Onboarding Ladder →](/getting-started/gradual-onboarding)** · **[Quick Start →](/getting-started/)** · **[Modular Companion Apps →](/getting-started/companion-modules)** · **[Manual Install (No Script) →](/getting-started/manual-install)**

---

## How Kompile compares

- **vs. Standalone coding CLIs (Claude Code, Codex, OpenCode, Hermes):** Kompile does not ask you to drop them. Standardize them underneath one shared memory, guardrail, budget, and verification layer over MCP, ACP, or the browser workspace — and extend the exact same fleet into research, crawling, and local models.
- **vs. Cloud memory SaaS & single-box scratchpads (Mem0, Honcho, Supermemory):** Replaces trapped local markdown notes and hosted cloud memory vendors with a local hybrid search and recall layer synced across your own machines and S3/R2 storage.
- **vs. Standalone RAG / vector databases:** Moves beyond flat top-$k$ text chunks to deterministic table graphs, explicit ontologies, fuzzy types, hybrid neuro-symbolic reasoning, and walkable proof traces with gap analysis.
- **vs. IT/SecOps MCP gateways (Obot, Mintive, Stacklok ToolHive):** Those sit at the network proxy layer for SSO, DLP, and SIEM logging. Kompile governs the agent's working loop, reasoning, and data layer, and runs cleanly behind any enterprise gateway.

**Next step:** **[Read the full comparison (Why Kompile) →](/concepts/why-kompile)**

---

## Common questions

**What is Kompile?**
Kompile is an Apache-2.0, local-first harness for standardizing how you operate fleets of AI agents at scale — uniting grounded knowledge work & research (knowledge graphs, ontologies, hybrid reasoning), data collection & ingestion, software engineering, and local model execution under one set of guardrails, memories, and inspectable reasoning traces.

**Do I have to give up Claude Code, Codex, OpenCode, or Hermes?**
No. Kompile connects to external CLIs over standard MCP, ACP v1, or side-by-side sessions in `kompile chat --web`, while sharing the same `.kompile/` memories, rules, and indexed knowledge across every tool.

**Can I combine a frontier model with small local models?**
Yes. A recommended pattern is letting a frontier model orchestrate crawls, inspect extraction previews, and refine schemas/rules while your small local model (via `local-runtime`) handles local extraction, routine worker tasks, and daily graph-backed queries — or you can run 100% locally end-to-end.

**Will this slow down my machine or require a cloud account?**
No. The base install is lightweight with no mandatory cloud proxy and no eager ML downloads. Heavy local models, embeddings, and companion UIs are opt-in add-ons (`kompile install <component>`), and all data stays on your own disk or machines you explicitly pair.

**Is Kompile free and open source?**
Yes. Kompile is licensed under Apache-2.0 with free local installation and prebuilt releases on GitHub. You bring your own model subscriptions, API keys, or local open-weight models.

---

## Reference directory

| Goal | Start here |
|---|---|
| **Get started fast** | **[Gradual Onboarding (Chat → Kourier → Graphs)](/getting-started/gradual-onboarding)** · **[Quick Start](/getting-started/)** · **[Manual Install](/getting-started/manual-install)** · **[Hands-On Walkthroughs](/getting-started/walkthroughs)** |
| **Grounded knowledge work & hybrid reasoning** | **[Hybrid Reasoning](/concepts/hybrid-reasoning)** · **[Reasoning Traces](/concepts/reasoning-traces)** · **[Ontologies & Fuzzy Types](/concepts/ontologies-and-type-schemas)** · **[Contextual Intelligence (:8083)](/getting-started/contextual-intelligence-walkthrough)** |
| **Data collection, crawling & connectors** | **[Crawling PDFs & Knowledge Graphs](/getting-started/pdf-crawl-graph-walkthrough)** · **[Crawl Manager (:8082)](/getting-started/crawl-manager-walkthrough)** · **[Fact Sheets](/concepts/fact-sheets)** · **[Integrations](/concepts/integrations)** |
| **Coding fleets, Drafts & review** | **[Coding Tools (:8084)](/coding/)** · **[24/7 Software Factories](/getting-started/software-factories)** · **[Code Index & Code Graph](/coding/code-index)** · **[LSP Checks](/coding/lsp)** |
| **Local model execution & orchestration** | **[Small Local Models + Graphs Overview](/getting-started/small-model-local-reasoning)** · **[Local Models & `local-runtime`](/local-models/)** · **[Model Staging (:8090)](/getting-started/model-staging-walkthrough)** |
| **Fleet governance, scheduling, recall & sync** | **[Kourier (:8085) & Async Ops](/getting-started/gradual-onboarding#level-2-escalate-from-interactive-chat-to-async-operations-with-kourier-8085)** · **[Harness Overview](/concepts/harness)** · **[Subagents](/concepts/subagents)** · **[Shared Recall & Local Search](/concepts/memory-layer-for-other-harnesses)** · **[Peers & Sources](/concepts/peers-and-sources)** |
| **Connect external CLIs, MCP & ACP** | **[Quickstarts by Audience](/getting-started/quickstarts)** · **[MCP Tools & Integration](/mcp/)** · **[ACP v1](/concepts/acp)** |
| **Purpose-built spins** | **[Krucible (Catalogs & Ops Decision Support)](/krucible/)** · **[Kronicle (Personal Brain & Recording)](/kronicle/)** |
| **Commands, configuration & benchmarks** | **[CLI & Slash Commands](/cli/)** · **[Configuration Reference](/configuration/)** · **[Running Evaluations (`kompile eval`)](/concepts/running-evals)** · **[118-Suite Graph & RAG Benchmarks](/concepts/graph-benchmarks)** |
| **Underneath the Hood: How the Engine Works** | **[Engine Overview](/under-the-hood/)** · **[How the Local Runtime Works](/local-models/runtime-architecture)** · **[DSP Compilation](/local-models/dsp-compilation)** · **[MCP Server Architecture](/mcp/server-architecture)** · **[Embeddable AOT Mobile Harness](/concepts/mobile-embeddable-harness)** · **[System Architecture](/architecture/)** |

</div>
