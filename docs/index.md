---
layout: home
title: Kompile | The Peer-Synced Workbench for Coding Agents
titleTemplate: false
description: Unify Claude Code, Codex, OpenCode, and Hermes with local search, peer-synced recall, and mechanical guardrails. Replaces single-box scratchpads and cloud memory SaaS.

hero:
  name: Kompile
  text: The Peer-Synced Workbench for Coding Agents
  tagline: Unify Claude Code, Codex, OpenCode, and Hermes with local search, peer-synced recall, and mechanical guardrails. Replaces single-box scratchpads and cloud memory SaaS.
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
    details: Keep Claude Code, Codex, OpenCode, Hermes, or Antigravity. Unify typed memories, cross-CLI transcripts, edit history, and local search in plain .kompile files synced across your machines over pinned TLS.
    link: /concepts/memory-layer-for-other-harnesses
    linkText: How peer-synced recall works
  - title: Stop Burning Frontier Quotas on Grunt Work
    details: Keep raw build and test log dumps out of context, cap expensive models on routine subagents, fail over automatically when rate limits hit, and catch spend spikes early with usage alarms.
    link: /concepts/cost-estimation
    linkText: Cost & quota controls
  - title: Make Smaller & Local Models Dependable
    details: Cheaper models ignore prompt advice once context gets noisy. Kompile enforces repo rules, file edit locks, staged diffs, and fail-closed LSP checks mechanically so smaller models ship clean code.
    link: /concepts/opinionated-harness
    linkText: How mechanical rails work
  - title: Use the Hardware You Already Own
    details: Pair laptops, build servers, and workstations over pinned-TLS peers. Search remote memories and logs zero-copy, sync scoped state via peers or S3/R2, and serve local models from your own workstation.
    link: /concepts/peers-and-sources
    linkText: Peers & local-first sync
  - title: Install Only the Apps You Need
    details: Start with the lightweight CLI and browser workspace. Add separate apps for PR/diff review, local models, or messy-data reasoning only when a job requires them.
    link: /getting-started/companion-modules
    linkText: Modular companions
  - title: "Crucible: Decision Support for Messy Data"
    details: Need decision support agents over messy catalogs, invoices, spreadsheets, and ERPs? Crucible is our dedicated decision-support harness for fuzzy ontologies, multi-hop reasoning, and proof traces.
    link: /crucible/
    linkText: Explore Crucible
---

<InstallWidget />

<div class="vp-doc" style="max-width: 820px; margin: 0 auto 48px;">

<p style="text-align: center; font-size: 0.92rem; opacity: 0.85; margin: -8px 0 36px;">
  <strong>Apache-2.0 Open Source</strong> · <strong>Free &amp; Local on Your Disk</strong> · <strong>No Mandatory Cloud Proxy</strong> · Works with <strong>Claude Code</strong>, <strong>Codex</strong>, <strong>OpenCode</strong>, <strong>Hermes</strong> &amp; <strong>Antigravity</strong>
</p>

## One peer-synced recall layer replaces single-box scratchpads and cloud memory SaaS

Kompile is an Apache-2.0, local-first workbench for developers running AI coding agents across multiple CLIs and machines. Instead of leaving notes trapped in single-machine markdown files (`MEMORY.md`, `CLAUDE.md`) or shipping private repo context to a hosted memory vendor, Kompile pairs **multi-harness recall**, **local hybrid search**, and **pinned-TLS peer sync** on your own hardware.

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

- **Plug into your existing CLI without switching:** Attach Kompile over standard MCP (`kompile mcp-stdio --daemon` or `kompile serve`), ACP v1, or open your existing Claude Code, Codex, OpenCode, and Antigravity sessions side by side in `kompile chat --web`.
- **Search everything locally with zero cloud database:** Built-in SQLite FTS5/BM25 and TF-IDF index typed Markdown memories (`user`, `feedback`, `project`, `reference`), transcripts across 7 external CLIs (`transcript_search`), historical coding-agent edits (`diff_index`), and open incident warnings. Add `local-runtime` to upgrade to local dense embeddings and rerankers.
- **Sync across your machines over pinned mutual TLS:** Pair laptops, build servers, and workstations directly with `kompile peer pair` for zero-copy remote search (`include_peers=true`), scoped state sync (or your own S3/R2/MinIO bucket), and remote workstation model serving (`--allow-models`).
- **Query workspace tools without exposing tokens:** Index Obsidian, Notion, Slack, Discord, Jira, Confluence, Google, OneDrive, Email, and 11 ERPs behind local encrypted credentials (`kompile auth`). External agents query the indexed knowledge over MCP without touching raw tokens.

**Next step:** **[Explore Peer-Synced Recall & Local Search →](/concepts/memory-layer-for-other-harnesses)** · **[2-Machine Peer Walkthrough →](/getting-started/peer-walkthroughs)** · **[Peers & Sources Architecture →](/concepts/peers-and-sources)**

---

## Mechanical rails fix what prompts alone cannot

### 1. Cut frontier quota waste from raw logs and worker tasks
Agents burn through 5-hour and weekly quotas by dumping raw build and test logs into context, looping on failing commands, or running top frontier models on routine worker tasks.

Kompile caches oversized tool outputs out-of-band as `ref:ID` handles paged on demand (`fetch_result`). Automatic compaction trims context before it degrades, subagent policies cap worker models, failover ladders route around rate limits, and weekly usage regression alarms flag spend spikes early.

### 2. Make smaller and local models ship reliable code
Cheaper open-weight APIs and local weights cut frontier API spend, right up until noisy context causes the model to ignore `AGENTS.md`, guess file paths, overwrite another agent's edits, or declare victory on broken code.

Kompile enforces the workflow mechanically instead of hoping a prompt holds. Pre-tool Enforcer rules block banned actions before execution, `edit_coordinator` locks files across concurrent agents, Drafts stage multi-file changes off your working tree, fail-closed LSP checks (`lsp action=check`) verify every touched file through real language servers, and an evidence-backed Judge flags shortcuts before work closes.

### 3. Switch CLIs or machines without losing working memory
Your best debugging notes live in Claude Code on a laptop, yesterday's refactor is in Codex on a build box, and a teammate uses OpenCode or Hermes. When a provider cuts rate limits or changes model behavior, switching usually means rebuilding your rules and memory from scratch.

Every agent connected to Kompile reads and writes the same plain, git-friendly `.kompile/` folder. Kompile auto-detects 7 external CLI stores (`claude-code`, `codex`, `hermes`, `agy`, `opencode`, `gemini`, `qwen`) for cross-CLI search and namespaced import, while pinned-TLS peers keep memories, skills, and transcripts searchable across every box you own.

**Next step:** **[See how mechanical rails work →](/concepts/opinionated-harness)** · **[Cost & quota controls →](/concepts/cost-estimation)** · **[Anatomy of a `.kompile` folder →](/concepts/anatomy-of-a-kompile-folder)**

---

## Add Kompile in three commands without changing your git workflow

```bash
# 1. Install the slim CLI & browser workspace (free, Apache-2.0)
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash

# 2. Open your existing Claude Code, Codex, OpenCode & Antigravity sessions side by side
kompile chat --web

# 3. Pair a second machine (workstation or build box) over pinned TLS for remote search & model serving
kompile peer listen --allow-models    # on your workstation
kompile peer pair <workstation-ip>    # on your laptop
```

**Will this slow down my CLI or break my git tree?** No. The base install is a standalone local CLI and browser workspace with no mandatory cloud proxy and no eager ML model downloads (dense embeddings load lazily only if you install `local-runtime`). All project state lives in plain Markdown and SQLite files under `.kompile/`, and multi-agent edits can stage in isolated Drafts before touching your working tree.

**Next step:** **[Follow the Quick Start →](/getting-started/)** · **[Quickstarts for Claude, Codex, Hermes & OpenCode →](/getting-started/quickstarts)** · **[Manual install (no script) →](/getting-started/manual-install)**

---

## Separate modular apps keep the base install light

Start with the core CLI and Web Harness. Install separate companion apps only when you need PR/diff review, local model serving, or verifiable reasoning over messy operational data (product catalogs, supplier spreadsheets, PDF invoices, and ERP exports):

| Surface | What it gives you | Install |
| --- | --- | --- |
| **CLI & Web Harness** *(default)* | Terminal and multi-project browser workspace (`:8081`), bidirectional 3rd-party CLI sessions, local and peer recall/search, cost alarms, guardrails, and MCP server. | Included with base install |
| **Coding Tools** | Dedicated browser PR/diff and staged-draft review UI (`:8084`), auto-linked from the Web Harness with one-click launch. | `kompile install coding-tools` |
| **Local Runtime & Model Staging** | Run local open-weight models, dense embeddings, OCR/VLMs, and OpenAI `/v1` serving (`:8090`) on your own hardware. | `kompile install local-runtime` · `kompile install model-staging` |
| **Crucible (Contextual Intelligence & Crawl Manager)** | Dedicated decision-support apps for messy operational data (`:8083` Graph Explorer, Fact Sheets, fuzzy ontologies, multi-hop reasoning traces with exact citations; `:8082` scheduled document and connector crawls). | `kompile install contextual-intelligence` · `kompile install crawl-manager` |

**Next step:** **[Explore Crucible (Decision Support) →](/crucible/)** · **[Modular Companion Apps →](/getting-started/companion-modules)** · **[Local Models & Serving →](/local-models/)**

---

## How Kompile compares to harnesses, memory SaaS, and MCP gateways

- **vs. Claude Code, Codex, OpenCode & Hermes:** Kompile does not ask you to drop them. Plug Kompile underneath them over MCP or ACP, or host their sessions in the browser workspace so switching providers takes seconds instead of a rebuild.
- **vs. Single-box scratchpads & hosted memory SaaS (Mem0, Honcho, Supermemory):** Replaces single-machine markdown notes and cloud memory vendors with a multi-layered local search stack federated across your own machines and S3/R2 buckets.
- **vs. Parallel worktree wrappers & cloud factories (Superset, Conductor, Factory, Amp):** Goes past parallel tabs with pre-tool Enforcer rules, file edit locks, staged Drafts, fail-closed LSP verification, and local-first multi-machine peers with no mandatory cloud sandbox.
- **vs. IT/SecOps MCP gateways (Obot, Mintive, Stacklok ToolHive):** Those sit at the network proxy layer for SSO, DLP, and SIEM logging. Kompile sits inside your agent's working loop and data layer, and runs cleanly behind any enterprise gateway.

**Next step:** **[Read the full comparison (Why Kompile) →](/concepts/why-kompile)** · **[Custom Harness & Vendor Integration →](/concepts/custom-harness-integration)**

---

## Common questions

**What is Kompile?**
Kompile (by GetKompile) is an open-source, Apache-2.0 local-first workbench for coding agents. It ships as a CLI, browser workspace (`:8081`), and MCP/ACP layer that adds peer-synced recall, local hybrid search, mechanical coding guardrails, and optional modular companion apps to the coding CLIs and models you already use.

**Do I have to stop using Claude Code, Codex, OpenCode, or Hermes?**
No. Kompile connects to external CLIs over standard MCP (`kompile mcp-stdio` or `kompile serve`), ACP v1, or bidirectional sessions in `kompile chat --web`. It also auto-detects existing memory and transcript stores from 7 external CLIs (`claude-code`, `codex`, `hermes`, `agy`, `opencode`, `gemini`, `qwen`).

**How does Kompile differ from cloud memory tools like Mem0, Honcho, or Supermemory?**
Kompile runs its entire search and recall stack locally on your disk (SQLite FTS5/BM25, TF-IDF, optional local dense embeddings, and `.kgraph` knowledge bases) and syncs across your laptops, build boxes, and workstations directly over pinned mutual TLS (`kompile peer`) or your own S3/R2/MinIO bucket — with zero third-party cloud database.

**Is Kompile free and open source?**
Yes. Kompile is licensed under Apache-2.0 with free local installation and prebuilt releases on GitHub. You bring your own LLM subscriptions, API keys, or local models.

---

## Install Kompile on your own machines

Apache-2.0 open source, local on your disk, and compatible with the coding CLIs you already run.

- **[Get Started Free (Quick Start) →](/getting-started/)**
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
| **Tackle messy catalogs, invoices & ERPs** | **[Crucible (Decision Support)](/crucible/)** · **[Data Wrangling & Messy Catalogs](/getting-started/data-wrangling-and-logistics)** · **[Worked Examples](/getting-started/worked-examples)** |
| **Run multi-model coding fleets 24/7** | **[24/7 Software Factories](/getting-started/software-factories)** · **[Coding Tools](/coding/)** · **[Harness Overview](/concepts/harness)** |
| **Look up commands & configuration** | **[CLI & Slash Commands](/cli/)** · **[Configuration Reference](/configuration/)** · **[Local Models](/local-models/)** |

</div>
