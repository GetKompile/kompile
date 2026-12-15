---
layout: home

hero:
  name: Kompile
  text: The Peer-Synced Workbench for Coding Agents
  tagline: Unify Claude Code, Codex, OpenCode, and Hermes with local search, peer-synced recall, and mechanical guardrails — replacing single-box scratchpads and cloud memory SaaS.
  image:
    light: /images/logo/kompile-logo-blue.svg
    dark: /images/logo/kompile-logo-white.svg
    alt: Kompile Logo
  actions:
    - theme: brand
      text: Get Started Free
      link: /getting-started/
    - theme: alt
      text: Peer-Synced Recall & Search
      link: /concepts/memory-layer-for-other-harnesses

features:
  - title: Peer-Synced Recall & Local Search
    details: Keep Claude Code, Codex, OpenCode, Hermes, or Antigravity. Unify typed memories, cross-CLI transcripts, edit history, and 100% local search in plain .kompile files synced across your machines over encrypted peers — zero cloud memory SaaS.
    link: /concepts/memory-layer-for-other-harnesses
    linkText: How peer-synced recall works
  - title: Stop Burning Frontier Quotas on Grunt Work
    details: Keep raw 40k-line log dumps out of context, cap expensive models on routine subagents, fail over automatically when rate limits hit, and catch spend spikes early with usage alarms.
    link: /concepts/cost-estimation
    linkText: Cost & quota controls
  - title: Make Smaller & Local Models Dependable
    details: Cheaper models ignore prompt advice once context gets noisy. Kompile enforces repo rules, file edit locks, staged diffs, and fail-closed LSP checks mechanically so smaller models ship clean code.
    link: /concepts/opinionated-harness
    linkText: How mechanical rails work
  - title: Use the Hardware You Already Own
    details: Pair laptops, build servers, and workstations over pinned-TLS peers — search remote memories and logs zero-copy, sync scoped state via peers or S3/R2, and serve local models from your own workstation without renting cloud sandboxes.
    link: /concepts/peers-and-sources
    linkText: Peers & local-first sync
  - title: Separate Modular Apps, Zero Bloat
    details: Start with the lightweight CLI and browser workspace, then install separate apps for PR/diff review, local models, or messy-data reasoning only when the job needs them.
    link: /getting-started/companion-modules
    linkText: Modular companions
  - title: Verifiable Reasoning Over Messy Data
    details: When your agents also tackle messy product catalogs, invoices, spreadsheets, or ERP exports, add the Contextual Intelligence companion app for fuzzy ontologies, multi-hop reasoning, and walkable proof traces.
    link: /getting-started/data-wrangling-and-logistics
    linkText: Wrangle messy data & catalogs
---

<InstallWidget />

<div class="vp-doc" style="max-width: 820px; margin: 0 auto 48px;">

<p style="text-align: center; font-size: 0.92rem; opacity: 0.85; margin: -8px 0 36px;">
  <strong>Apache-2.0 Open Source</strong> · <strong>Free &amp; 100% Local on Your Disk</strong> · <strong>Zero Mandatory Cloud Proxy</strong> · Works with <strong>Claude Code</strong>, <strong>Codex</strong>, <strong>OpenCode</strong>, <strong>Hermes</strong> &amp; <strong>Antigravity</strong>
</p>

## One peer-synced recall & search layer across every agent and machine

Most developers running AI coding agents are stuck choosing between **single-machine markdown scratchpads** (`MEMORY.md`, `CLAUDE.md`) that don't travel between CLIs or boxes, and **paid cloud memory SaaS** that ships private repo context to a third-party database.

Kompile replaces that patchwork with **multi-harness recall**, **100% local search**, and **encrypted peer-to-peer sync** on hardware you already own:

```text
  Laptop (Claude Code · Hermes · Cursor · Kompile CLI)
      │
      ├──► Local .kompile/ index (typed memories · cross-CLI transcripts · edit history · SQLite BM25/dense search)
      │
      ├──◄── Pinned-TLS Peer Mesh (kompile peer, no cloud relay) ──► Build Box (Codex · OpenCode · CI subagents)
      │                                                           └──► Workstation (local-runtime · --allow-models · .kgraph)
      │
      └──► Unified Sources (S3 / R2 / MinIO · Obsidian · Notion · Slack · Jira · Drive · Email · ERPs)
```

- **Plug into any harness without switching:** Attach Kompile over standard MCP (`kompile mcp-stdio --daemon` / `kompile serve`), ACP v1, or open your existing Claude Code, Codex, OpenCode, and Antigravity sessions side by side in `kompile chat --web`.
- **100% local search & searchable agent history:** Built-in SQLite FTS5/BM25 + TF-IDF indexes typed Markdown memories (`user`, `feedback`, `project`, `reference`), past transcripts across 7+ CLIs (`transcript_search`), historical coding-agent edits (`diff_index`), and open incident warnings — upgrading automatically to local dense embeddings and rerankers with `local-runtime`.
- **Encrypted peer architecture across your machines:** Pair laptops, build servers, and workstations over pinned mutual TLS (`kompile peer pair`) for zero-copy remote search (`include_peers=true`), scoped state sync (or your own S3/R2/MinIO bucket), and remote workstation model serving (`--allow-models`).
- **Workspace connectors without leaking tokens:** Index Obsidian, Notion, Slack, Discord, Jira, Confluence, Google/OneDrive, Email, and ERPs behind local encrypted credentials (`kompile auth`) so external harnesses query knowledge without ever touching raw tokens.

**Next step:** **[Explore Peer-Synced Recall & Local Search →](/concepts/memory-layer-for-other-harnesses)** · **[2-Machine Peer Walkthrough →](/getting-started/peer-walkthroughs)** · **[Peers & Sources Architecture →](/concepts/peers-and-sources)**

---

## What breaks in multi-agent engineering — and how Kompile fixes it

### 1. Frontier quotas vanish into grunt work and log dumps
Agents blow through 5-hour or weekly limits — or rack up surprise API bills — by dumping 40,000 lines of build output into context, looping on failing commands, or running top frontier models on routine worker tasks.

- **Concrete guardrails:** Large tool outputs cache out-of-band as `ref:ID` handles paged on demand (`fetch_result`), automatic compaction trims bloat before context collapses, subagent policies cap worker models, failover ladders route around provider throttles, and weekly usage regression alarms catch burn spikes early.

### 2. Smaller and local models fall apart without mechanical rails
Cheaper open-weight APIs and local models save a fortune — until noisy context makes them ignore `AGENTS.md`, guess file paths, overwrite another agent's edits, or declare victory on broken code.

- **Concrete guardrails:** Pre-tool **Enforcer** rules block bad commands before execution, `edit_coordinator` locks files across concurrent agents, **Drafts** stage multi-file changes cleanly off your working tree, fail-closed **LSP checks** (`lsp action=check`) verify every touched file through real language servers, and an evidence-backed **Judge** flags shortcuts before work is marked done.

### 3. Switching CLIs or machines wipes out your working memory
Your best debugging context lives in Claude Code on your laptop, yesterday's refactor is in Codex on a build box, and a teammate uses OpenCode or Hermes. When a provider cuts limits or degrades a model, switching means rebuilding your rules and memory from scratch.

- **Concrete guardrails:** Every agent reads and writes the same plain, git-friendly `.kompile/` folder; 7+ external CLI stores are auto-detected for instant cross-CLI search and namespaced import; and pinned-TLS peers keep memories, skills, and transcripts searchable across every box you own.

**Next step:** **[See how mechanical rails work →](/concepts/opinionated-harness)** · **[Cost & quota controls →](/concepts/cost-estimation)** · **[Anatomy of a `.kompile` folder →](/concepts/anatomy-of-a-kompile-folder)**

---

## Start in 5 minutes without throwing anything away

Keep your existing coding CLI and adopt Kompile one step at a time:

```bash
# 1. Install the slim CLI & browser workspace (free, Apache-2.0)
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash

# 2. Open your existing Claude Code, Codex, OpenCode & Antigravity sessions side by side
kompile chat --web

# 3. Pair a second machine (workstation or build box) over pinned TLS for remote search & model serving
kompile peer listen --allow-models    # on your workstation
kompile peer pair <workstation-ip>    # on your laptop
```

**Next step:** **[Follow the 5-minute Quick Start →](/getting-started/)** · **[Quickstarts for Claude, Codex, Hermes & OpenCode →](/getting-started/quickstarts)** · **[Manual install (no script) →](/getting-started/manual-install)**

---

## Optional modular apps — install only what the job needs

The default install stays light (CLI + browser workspace). Add separate companion apps only when you need them — including **verifiable reasoning over messy business data** (product catalogs, supplier spreadsheets, PDF invoices, and ERP exports):

| Surface | What it gives you | Install |
| --- | --- | --- |
| **CLI & Web Harness** *(default)* | Terminal & multi-project browser workspace (`:8081`), bidirectional 3rd-party CLI sessions, local & peer recall/search, cost alarms, guardrails, and MCP server. | Included with base install |
| **Coding Tools** | Dedicated browser PR/diff and staged-draft review UI (`:8084`), auto-linked from the Web Harness with one-click launch. | `kompile install coding-tools` |
| **Local Runtime & Model Staging** | Run local open-weight models, dense embeddings, OCR/VLMs, and OpenAI `/v1` serving (`:8090`) on your own hardware. | `kompile install local-runtime` · `kompile install model-staging` |
| **Contextual Intelligence & Crawl Manager** | Separate apps for messy real-world data (`:8083` Graph Explorer, Fact Sheets, fuzzy ontologies, multi-hop reasoning traces with exact citations; `:8082` scheduled document & connector crawls). | `kompile install contextual-intelligence` · `kompile install crawl-manager` |

**Next step:** **[Modular Companion Apps →](/getting-started/companion-modules)** · **[Wrangle Messy Data, Catalogs & ERPs →](/getting-started/data-wrangling-and-logistics)** · **[Local Models & Serving →](/local-models/)**

---

## Why Kompile? (vs. Other Harnesses, Memory Tools & MCP Gateways)

Once you see how peer-synced recall, mechanical rails, and modular apps work together, here is how Kompile fits next to the rest of the ecosystem:

- **vs. Claude Code, Codex, OpenCode & Hermes:** You don't have to replace them. Kompile plugs underneath them over MCP/ACP or hosts their sessions bilaterally so switching providers or surviving quota crunches takes seconds instead of rebuilding your workflow.
- **vs. Single-box scratchpads & hosted memory SaaS (Mem0, Honcho, Supermemory):** Replaces fragile local markdown files and cloud memory vendors with a multi-layered, 100% local search stack federated across your own machines and S3/R2 buckets.
- **vs. Worktree wrappers & cloud factories (Superset, Conductor, Factory, Amp):** Goes beyond parallel tabs with pre-tool Enforcer rules, edit locks, staged Drafts, fail-closed LSP verification, and local-first multi-machine peers — with no mandatory cloud sandbox.
- **vs. IT/SecOps MCP gateways (Obot, Mintive, Stacklok ToolHive):** Those sit at the network proxy layer for SSO, DLP, and SIEM logging. Kompile sits *inside* your agent's working loop and data layer — and runs cleanly behind any enterprise gateway.

**Next step:** **[Read the full comparison (Why Kompile) →](/concepts/why-kompile)** · **[Custom Harness & Vendor Integration →](/concepts/custom-harness-integration)**

---

## Ready to unify your coding agents on hardware you own?

Kompile is **Apache-2.0 open source**, runs locally with zero mandatory cloud account, and drops straight into the CLIs you already use.

- **[Get Started Free (5-Minute Quick Start) →](/getting-started/)**
- **[Connect Two Machines Over Pinned TLS →](/getting-started/peer-walkthroughs)**
- **[Browse Releases & Checksums on GitHub →](https://github.com/GetKompile/kompile/releases)**

> [!TIP]
> **Using an external AI coding agent?** Point it at Kompile's public **[Agent Skill (`SKILL.md`)](/concepts/agent-skill)** (`https://getkompile.github.io/kompile/SKILL.md`) so it knows how to operate inside and configure the harness automatically.

---

## Reference directory

| Goal | Start here |
|---|---|
| **Get running fast** | **[Quick Start](/getting-started/)** · **[Manual Install (No Script)](/getting-started/manual-install)** · **[CLI vs. Web Harness](/getting-started/cli-vs-web)** |
| **Unify recall, search & peers across CLIs** | **[Peer-Synced Recall & Local Search](/concepts/memory-layer-for-other-harnesses)** · **[Peers & Sources](/concepts/peers-and-sources)** · **[2-Machine Peer Walkthrough](/getting-started/peer-walkthroughs)** |
| **Connect your provider or existing CLI** | **[Quickstarts by Audience](/getting-started/quickstarts)** (Claude, Codex, Antigravity, Copilot, OpenCode, OpenRouter, Fireworks, Together, Local Models) |
| **Build on Kompile in your own harness or IDE** | **[Custom Harness & Vendor Integration](/concepts/custom-harness-integration)** · **[MCP Tools](/mcp/)** · **[ACP v1](/concepts/acp)** |
| **Tackle messy catalogs, invoices & ERPs** | **[Data Wrangling & Messy Catalogs](/getting-started/data-wrangling-and-logistics)** · **[Worked Examples](/getting-started/worked-examples)** |
| **Run multi-model coding fleets 24/7** | **[24/7 Software Factories](/getting-started/software-factories)** · **[Coding Tools](/coding/)** · **[Harness Deep Dive](/concepts/harness)** |
| **Look up commands & configuration** | **[CLI & Slash Commands](/cli/)** · **[Configuration Reference](/configuration/)** · **[Local Models](/local-models/)** |

</div>
