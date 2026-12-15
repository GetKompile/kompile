---
layout: home

hero:
  name: Kompile
  text: The Local-First Agent Workbench
  tagline: A local CLI, browser workspace, and peer-synced MCP layer for Claude Code, Codex, OpenCode, Hermes, and local models — unifying cross-agent recall & local search across your machines, mechanical guardrails that make cheaper models reliable, and verifiable reasoning over messy real-world data.
  image:
    light: /images/logo/kompile-logo-blue.svg
    dark: /images/logo/kompile-logo-white.svg
    alt: Kompile Logo
  actions:
    - theme: brand
      text: Get Started
      link: /getting-started/
    - theme: alt
      text: Peer-Synced Recall & Search
      link: /concepts/memory-layer-for-other-harnesses
    - theme: alt
      text: Messy Data & Reasoning
      link: /getting-started/data-wrangling-and-logistics
    - theme: alt
      text: View on GitHub
      link: https://github.com/GetKompile/kompile

features:
  - title: Peer-Synced Recall & Local Search
    details: Keep Claude Code, Codex, OpenCode, Hermes, or Antigravity. Unify typed memories, cross-CLI transcripts, edit history, and 100% local search in plain .kompile files synced across your machines over encrypted peers — zero cloud memory SaaS.
    link: /concepts/memory-layer-for-other-harnesses
    linkText: How peer-synced recall works
  - title: Stop Burning Frontier Quotas on Grunt Work
    details: Route routine tasks and subagents to cheaper open-weight or local models without quality collapsing, catch spend spikes early with usage alarms, and stop runaway context loops.
    link: /concepts/cost-estimation
    linkText: Cost & quota controls
  - title: Make Smaller & Local Models Dependable
    details: Cheaper models ignore prompt advice the moment context gets noisy. Kompile enforces repo rules, edit locks, staged diffs, and compiler/LSP checks mechanically so smaller models ship clean work.
    link: /concepts/opinionated-harness
    linkText: How mechanical rails work
  - title: Stop Hallucinating on Messy Data
    details: Plain RAG guesses when catalogs, invoices, spreadsheets, and ERP exports have overlapping schemas. Reconcile fuzzy types, run multi-hop reasoning, and inspect proof traces with exact references.
    link: /getting-started/data-wrangling-and-logistics
    linkText: Wrangle messy data & catalogs
  - title: Use the Hardware You Already Own
    details: Pair laptops, build servers, and workstations over pinned-TLS peers — search remote memories and logs zero-copy, sync scoped state via peers or S3/R2, and serve local models from your own workstation without renting cloud sandboxes.
    link: /concepts/peers-and-sources
    linkText: Peers & local-first sync
  - title: Separate Modular Apps, Zero Bloat
    details: Start with the lightweight CLI and browser workspace, then install separate apps for messy-data reasoning, document crawling, diff review, or local models only when you need them.
    link: /getting-started/companion-modules
    linkText: Modular companions
---

<InstallWidget />

<div class="vp-doc" style="max-width: 820px; margin: 0 auto 48px;">

## One peer-synced recall & search layer across every agent and machine

Generic "AI memory" plugins trap notes in a single-machine markdown scratchpad or ship private context to a paid cloud database. Kompile combines **multi-harness recall**, **100% local search**, and **encrypted peer-to-peer federation** so every agent on every machine you own shares one verifiable state layer:

```text
  Laptop (Claude Code · Hermes · Cursor · Kompile CLI)
      │
      ├──► Local .kompile/ index (typed memories · cross-CLI transcripts · edit history · local BM25/dense search)
      │
      ├──◄── Pinned-TLS Peer Mesh (kompile peer, no cloud relay) ──► Build Box (Codex · OpenCode · CI subagents)
      │                                                           └──► Workstation (local-runtime · --allow-models · .kgraph)
      │
      └──► Unified Sources (S3 / R2 / MinIO · Obsidian · Notion · Slack · Jira · Drive · Email · ERPs)
```

- **Plug into any harness without switching:** Keep Claude Code, Codex, OpenCode, Hermes, Antigravity, or your own custom harness — attach Kompile over standard MCP (`kompile mcp-stdio` / `kompile serve`), ACP v1, or open their sessions directly in `kompile chat --web`.
- **100% local search & searchable agent history:** Query typed Markdown memories (`user`, `feedback`, `project`, `reference`), past transcripts across 7+ external CLIs (`transcript_search`), historical coding-agent edits (`diff_index`), incident guards, and local `.kgraph` knowledge bases using built-in SQLite FTS5/BM25 + TF-IDF — upgrading automatically to local dense embeddings and rerankers with `local-runtime`.
- **Encrypted peer architecture across your machines:** Pair laptops, build servers, and workstations directly over pinned mutual TLS (`kompile peer`) for zero-copy federated search (`include_peers=true`), scoped state sync (or your own S3/R2/MinIO bucket), and remote workstation model serving (`--allow-models`) with zero cloud sandboxes.
- **Workspace & subscription connectors without leaking tokens:** Index Obsidian, Notion, Slack, Discord, Jira, Confluence, Google/OneDrive, Email, and ERPs behind local encrypted credentials so external harnesses query knowledge without ever touching raw tokens.

Explore **[Peer-Synced Recall & Local Search](/concepts/memory-layer-for-other-harnesses)**, **[Peers & Sources Architecture](/concepts/peers-and-sources)**, **[2-Machine Peer Walkthrough](/getting-started/peer-walkthroughs)**, or **[Custom Harness & Vendor Integration](/concepts/custom-harness-integration)**.

---

## The four problems people actually hit with AI agents

### 1. Your token bill and rate limits vanish into grunt work
You hit a 5-hour or weekly limit — or wake up to an ugly API invoice — because an agent dumped 40,000 lines of build output into context, looped on a failing command, or ran your most expensive frontier model on tasks a cheap open-weight or local model should have handled.

**How Kompile stops the bleeding:** Bounded tools keep raw log dumps out of context, automatic compaction trims bloat before context collapses, subagent policies ban expensive models from worker tasks, model failover switches routes when a provider throttles you, and weekly usage regression alarms flag burn spikes before your budget is gone.

### 2. Your memory and workflows are trapped inside one vendor
Your best context lives in Claude Code on your laptop. Yesterday's refactor is in Codex on a build box. A teammate runs OpenCode or Antigravity. The day a vendor raises prices, tightens rate limits, or quietly degrades a model, switching means rebuilding your memory, rules, and habits from scratch.

**How Kompile breaks lock-in:** You don't have to stop using Claude Code, Codex, Antigravity, or OpenCode. Plug Kompile into your existing CLIs over MCP or open their sessions directly in the browser workspace. Every agent reads and writes the same plain-file `.kompile/` folder — shared memory, shared rules, shared transcripts, and encrypted peer sync across all your machines.

### 3. Smaller and local models fall apart without rails
Everyone *wants* to save money by routing work to cheaper APIs or local weights on their own GPU. In practice, the moment you drop down from a top frontier model, agents ignore `AGENTS.md`, guess file paths, clobber another agent's edits, or declare victory on code that doesn't compile.

**How Kompile makes smaller models reliable:** Instead of hoping a prompt holds, Kompile enforces the workflow mechanically. Rules run *before* tools execute, concurrent agents lock files automatically, edits stage cleanly in drafts before touching your working tree, real language servers verify every changed file, and an evidence-backed Judge catches shortcuts before work is marked done.

### 4. Plain search hallucinates on messy real-world data
Point an agent at 50,000 SKUs, supplier spreadsheets, PDF invoices, payment ledgers, or PIM/ERP exports, and chunk-based RAG grabs a few similar paragraphs and fabricates an answer. Real operational data has inconsistent aliases, overlapping categories, and multi-hop rules across systems — and nobody can trust an answer that can't show its proof.

**How Kompile makes messy data verifiable:** Add the separate **Contextual Intelligence** (`:8083`) and **Crawl Manager** (`:8082`) companion apps when you need them. Kompile sorts ambiguous and overlapping types with fuzzy ontologies, runs multi-hop reasoning across linked records, and outputs walkable reasoning traces showing the exact source facts, rules fired, conflicting evidence, and missing-data gaps.

---

## Start in 5 minutes without throwing anything away

1. **Keep your current coding CLI** — install Kompile, attach it over MCP or run `kompile chat --web` to open your existing Claude Code, Codex, OpenCode, or Antigravity sessions side by side with shared memory and guardrails.
2. **Shift routine work to cheaper or local models** — set subagent model caps and failover ladders once; let Kompile's Enforcer, LSP checks, and Drafts keep quality consistent across models.
3. **Add companion apps only when the job needs them** — install `contextual-intelligence` and `crawl-manager` for messy data & verifiable reasoning, `coding-tools` for browser PR/diff review, or `local-runtime` to run models on your own hardware.

---

## Separate modular apps — install only what you need

| Surface | What it gives you | Start with |
| --- | --- | --- |
| **CLI & Web Harness** *(default)* | Lightweight terminal & multi-project browser workspace (`:8081`), bidirectional 3rd-party sessions, local & peer logs, cost/usage alarms, guardrails, and MCP tools. | `install.sh` / `install.ps1` or [Manual install](/getting-started/manual-install) |
| **Contextual Intelligence & Crawl Manager** | Separate apps for messy data (`:8083` Graph Explorer, Fact Sheets, fuzzy types, multi-hop reasoning traces; `:8082` scheduled document & connector crawls). | `kompile install contextual-intelligence` · `kompile install crawl-manager` |
| **Coding Tools** | Dedicated browser PR/diff and staged-draft review UI (`:8084`), auto-linked from the Web Harness with one-click launch. | `kompile install coding-tools` |
| **Local Runtime & Model Staging** | Run open-weight local models, dense embeddings, OCR/VLMs, and model conversion on your own hardware (no mandatory cloud sandbox). | `kompile install local-runtime` · `kompile install model-staging` |

See **[Modular Companion Apps](/getting-started/companion-modules)** for the full breakdown, or **[Anatomy of a `.kompile` Folder](/concepts/anatomy-of-a-kompile-folder)** to see everything stored on disk and what syncs across machines.

---

## Why Kompile? (vs. Other Harnesses, Memory Tools & MCP Gateways)

Once you've seen how Kompile's peer-synced recall, mechanical guardrails, and modular apps fit together, here is how it compares to the tools already in your stack:

- **Not a replacement for your favorite CLI:** Keep Claude Code, Codex, OpenCode, Hermes, or Antigravity — Kompile plugs into them over MCP/ACP or hosts their sessions bilaterally so switching providers or surviving quota crunches takes seconds instead of a rebuild.
- **Not a single-box scratchpad or paid cloud memory SaaS:** Replaces fragile single-machine markdown notes and hosted memory vendors with a multi-layered, 100% local search stack federated across your own machines and S3/R2 buckets.
- **Not an IT/SecOps MCP gateway:** Tools like Obot, Mintive, and Stacklok ToolHive sit at the network proxy layer for SSO, DLP, and SIEM logging. Kompile sits *inside* your agent's working loop and data layer to cut waste and make models consistent — and works cleanly behind any enterprise gateway.

Read the full comparison in **[Why Kompile (vs. Harnesses, Software Factories & MCP Gateways)](/concepts/why-kompile)**, **[Why Kompile Is Opinionated](/concepts/opinionated-harness)**, or **[Integrating Kompile Into Your Custom Harness](/concepts/custom-harness-integration)** if you build your own harness or IDE.

---

## Where to go next

| Goal | Start here |
|---|---|
| **Get running fast** | **[Quick Start](/getting-started/)** · **[Manual Install (No Script)](/getting-started/manual-install)** · **[CLI vs. Web Harness](/getting-started/cli-vs-web)** |
| **Unify recall, search & peers across CLIs** | **[Peer-Synced Recall & Local Search](/concepts/memory-layer-for-other-harnesses)** · **[Peers & Sources](/concepts/peers-and-sources)** · **[2-Machine Peer Walkthrough](/getting-started/peer-walkthroughs)** |
| **Connect your provider or existing CLI** | **[Quickstarts by Audience](/getting-started/quickstarts)** (Claude, Codex, Antigravity, Copilot, OpenCode, OpenRouter, Fireworks, Together, Local Models) |
| **Tackle messy catalogs, invoices & ERPs** | **[Data Wrangling & Messy Catalogs](/getting-started/data-wrangling-and-logistics)** · **[Worked Examples](/getting-started/worked-examples)** |
| **Run multi-model coding fleets 24/7** | **[24/7 Software Factories](/getting-started/software-factories)** · **[Coding Tools](/coding/)** · **[Harness Deep Dive](/concepts/harness)** |
| **Understand how Kompile compares** | **[Why Kompile (vs. Alternatives)](/concepts/why-kompile)** · **[Why Kompile Is Opinionated](/concepts/opinionated-harness)** · **[Custom Harness Vendors](/concepts/custom-harness-integration)** |
| **Look up commands, MCP tools & config** | **[CLI & Slash Commands](/cli/)** · **[MCP Tools](/mcp/)** · **[Configuration Reference](/configuration/)** · **[Local Models](/local-models/)** |

> [!TIP]
> **Using an external AI coding agent?** Point it at Kompile's public **[Agent Skill (`SKILL.md`)](/concepts/agent-skill)** (`https://getkompile.github.io/kompile/SKILL.md`) so it knows how to operate inside and configure the harness automatically.

</div>
