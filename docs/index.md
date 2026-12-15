---
layout: home

hero:
  name: Kompile
  text: The Federated Agent Runtime
  tagline: Set up and govern diverse agents across machines and data systems — built for 24/7 software factories and large-scale data wrangling over messy, ambiguous data.
  image:
    light: /images/logo/kompile-logo-blue.svg
    dark: /images/logo/kompile-logo-white.svg
    alt: Kompile Logo
  actions:
    - theme: brand
      text: Get Started
      link: /getting-started/
    - theme: alt
      text: 24/7 Software Factories
      link: /getting-started/software-factories
    - theme: alt
      text: Data Wrangling & Messy Catalogs
      link: /getting-started/data-wrangling-and-logistics
    - theme: alt
      text: View on GitHub
      link: https://github.com/GetKompile/kompile

features:
  - title: Federated Across Systems & Vendors
    details: Connect laptops, workstations, team storage, external agent CLIs (Claude, Codex, Antigravity, Copilot, OpenCode), and workspace data sources over encrypted peers and unified sources without vendor lock-in.
    link: /concepts/peers-and-sources
    linkText: Explore peers & sources
  - title: 24/7 Team Software Factories
    details: Run a wide variety of agents around the clock to serve a team — with live monitors, auto-compaction, model failover, shared memories/skills, and multi-project browser supervision.
    link: /getting-started/software-factories
    linkText: Build a software factory
  - title: Built-In Code Control & Review
    details: Keep fast-moving agent fleets safe with deterministic pre-tool guardrails, file edit locks, staged reviewable drafts, searchable per-agent diffs, fail-closed language-server checks, and automatic test milestones.
    link: /coding/
    linkText: Explore coding & review tools
  - title: Messy Data & Ambiguous Types
    details: Wrangle high-volume catalogs, invoices, and transaction ledgers across e-commerce, marketplaces, logistics, finance, and ERP/PIM exports by reconciling aliases, hierarchies, and fuzzy (overlapping or uncertain) types instead of forcing brittle buckets.
    link: /getting-started/data-wrangling-and-logistics
    linkText: Wrangle messy data & catalogs
  - title: Multi-Hop Reasoning With Traces
    details: Answer complex multi-hop questions across linked entities and rules while leaving walkable reasoning traces so every agent can examine the chain of evidence and show its exact references.
    link: /concepts/reasoning-traces
    linkText: Inspect reasoning traces
  - title: Modular Companions & Any Model
    details: Start with the core CLI and browser workspace, mix cloud subscriptions, open-weight APIs, or local models, and add Contextual Intelligence (:8083), Crawl Manager (:8082), or Model Staging (:8090) only when needed.
    link: /getting-started/companion-modules
    linkText: Modular companions quickstart
---

<InstallWidget />

<div class="vp-doc" style="max-width: 820px; margin: 0 auto 48px;">

## Two workloads Kompile is built for

Kompile lets you set up and coordinate agents across different machines, models, and data silos under one governed runtime — built specifically for two high-friction jobs:

### 1. 24/7 Software Factories (Serving a Team & Shipping Faster)
Running one coding agent on a laptop is easy; running a **fleet of different agents across machines 24/7 to serve a real engineering team** is where ad-hoc setups break down. Kompile gives your team one federated runtime to orchestrate Claude, Codex, Antigravity (`agy`), GitHub Copilot, OpenCode, open-weight APIs, and local models together:

- **Control execution mechanically:** [The Enforcer](/concepts/enforcer) enforces repo rules before tools run, [Edit Coordination](/concepts/edit-coordinator-message-bus) prevents concurrent workers from clobbering the same file, [Resource Policies](/resource-policies) keep builds out of each other's way, and [Subagent](/concepts/subagents) budgets cap concurrency and spend.
- **Review code with full attribution:** Stage agent edits cleanly in [Draft Workflow](/coding/draft-workflow) before touching the working tree, audit every edit by agent and model in [Diff Index](/coding/diff-index), verify touched files with fail-closed [LSP Checks](/coding/lsp), require [Quorum Reviews](/concepts/subagents), and track real [Test Milestones](/coding/test-milestones).
- **Keep teams moving 24/7:** Pair [Background Monitors](/concepts/monitors), automatic [Context Compaction](/concepts/compaction), model failover, [The Judge](/concepts/judge) drift checks, and [Peers & Sources](/concepts/peers-and-sources) so shared team memories, skills, and transcripts stay in sync across machines.

Read the playbook: **[24/7 Software Factories](/getting-started/software-factories)**.

### 2. Large-Scale Data Wrangling & High-Volume Catalogs
Real operational data is never clean. Across **e-commerce storefronts, marketplaces, logistics & supply chains, procurement, manufacturing BOMs, invoices & AP/AR ledgers, payment transaction streams, and any system packed with thousands of items or records** — spanning vendor spreadsheets, PIM/ERP exports, product catalogs, bank feeds, PDF invoices, compliance docs, and email threads — the hardest problem is answering complex questions when **types are ambiguous, overlapping, or inconsistently named** across systems. Plain keyword or vector search pulls similar-looking paragraphs, misses links across records, and leaves agents guessing.

Kompile equips federated agents with a portable knowledge graph (`.kgraph` — a self-contained archive of entities, relationships, source excerpts, and reasoning models) and structured reasoning tools:

- **Sort through ambiguous types first:** Combine [Type Schemas, Ontologies & Fuzzy Types](/concepts/ontologies-and-type-schemas) with entity resolution so duplicate listings, vendor aliases, and revised invoices merge cleanly and uncertain or multi-category items/transactions carry graded memberships rather than being misclassified or dropped.
- **Run multi-hop reasoning across messy records:** Walk linked entities and rules (such as product/SKU → bundle → fulfillment zone → shipping policy, or PO → vendor invoice → credit memo → bank settlement) using [Knowledge Graphs & Grounded Reasoning](/concepts/graphs-and-reasoning) instead of hoping one text chunk holds the whole answer.
- **Leave reasoning traces so agents show their references:** Every deduction produces an inspectable [Reasoning Trace](/concepts/reasoning-traces) — rules fired, calculations, observed source facts, supporting vs. rebutting evidence, and explicit missing-data gaps — so agents can verify their own chain of thought and cite exact references back to your team.

Read the playbook: **[Large-Scale Data Wrangling & High-Volume Catalogs](/getting-started/data-wrangling-and-logistics)**, dive into **[SKUs, Logistics & Type Hierarchies](/getting-started/sku-catalog-type-hierarchies)**, or walk through concrete scenarios in **[Worked Examples & Test Cases (Large SKUs & Invoices)](/getting-started/worked-examples)**.

## What the Kompile runtime assumes

Kompile is built around three practical assumptions about running federated AI agents on real codebases and real enterprise data — and every tool, policy, and configuration layer reflects them:

- **Agents run 24/7 across systems — always with live supervision.** Long autonomous loops, background builds, cross-machine [Peers & Sources](/concepts/peers-and-sources), and parallel [Subagents](/concepts/subagents) are first-class, backed by [Background Monitors](/concepts/monitors), automatic [Context Compaction](/concepts/compaction), model failover, cross-session [Resume](/concepts/import-and-resume), and live reconnect in the [Web Harness](/concepts/web-harness). Continuous execution is paired with continuous visibility: [Cost & Quota Tracking](/concepts/cost-estimation), [Test Milestones](/coding/test-milestones), mandatory subagent progress reports, and full [Auditing & Provenance](/concepts/auditing).
- **Assume agents will violate rules or guess on messy data — verify mechanically.** Prompts are guidance, not a boundary. For engineering work, **[The Enforcer](/concepts/enforcer)** blocks rule violations before execution, **[Draft Workflow](/coding/draft-workflow)** and **[Diff Index](/coding/diff-index)** make every change reviewable, fail-closed **[LSP Verification](/coding/lsp)** checks touched files, and **[The Judge](/concepts/judge)** audits outcomes against observed evidence. For data wrangling, **[Graphs & Grounded Reasoning](/concepts/graphs-and-reasoning)** and **[Reasoning Traces](/concepts/reasoning-traces)** force claims to show their references, confidence, and missing-evidence gaps.
- **Built for a wide variety of models — from small local weights to frontier leads.** Smaller and open-weight models break down fastest when forced to wade through raw shell dumps or unstructured document piles. Kompile's bounded coding tools ([Local Code Index](/coding/code-index), [File Context](/coding/file-context), [LSP](/coding/lsp)), structured type/graph tools, target-aware [Compaction](/concepts/compaction), reusable [Skills](/concepts/skill-manager), and multi-model [Workflows](/cli/workflows) let small local models, fast open-weight APIs, and frontier leads collaborate reliably under one runtime.

## What Kompile is not

Kompile is deliberately opinionated — it is built for tight, safeguarded agentic workflows, not as a thin wrapper or a blank canvas:

- **Not a single-vendor harness (Claude Code, Codex, Antigravity, etc.).** Kompile can orchestrate and inject tools into those CLIs, import and resume their transcripts, and run their models directly — without locking your workflows, memory, skills, or rules to one provider's API, quota policy, or uptime.
- **Not a "build-your-own harness" toolkit (like Pi).** Instead of handing you minimal primitives and asking you to wire your own safety rails, Kompile ships pre-built, opinionated guardrails out of the box — deterministic pre-tool enforcement, fail-closed LSP verification, draft staging, edit locks, subagent admission/budget caps, and evidence-backed judging.
- **Built to withstand sudden behavioral drift.** Model quality fluctuates in the real world — whether from silent provider cost-saving / quantization, post-compaction drift, accidental hallucinations, or reckless shell commands. Kompile's opinionated safeguards ([The Enforcer](/concepts/enforcer), [The Judge](/concepts/judge), [Auditing & Provenance](/concepts/auditing), and model failover) assume those dips will happen and keep your repository, builds, and quotas protected when they do. Read the full rationale in **[Why Kompile Is Opinionated](/concepts/opinionated-harness)**.

## Modular ways to run Kompile

| Surface | What it gives you | Start with |
| --- | --- | --- |
| **CLI & Web Harness** | Interactive terminal and multi-project [Web Harness](/concepts/web-harness) (`:8081` — bidirectional 3rd-party sessions, `/logs` with remote peer logs, inline failed-turn diagnostics, `/integrations`, `/channels`, `/sources`, `/insights`, `/storage`, and embedded PTY terminal), [MCP](/mcp/) tools, agent passthrough, [LSP](/coding/lsp) & [Code Index](/coding/code-index), and self-updates. | `install.sh` / `install.ps1` *(default)* or [Manual install](/getting-started/manual-install) |
| **Standalone Companions** | Add individual workspaces and services only when you need them: **[Coding Tools](/getting-started/companion-modules)** (`:8084` — PR/diff review & code review UI), **[Contextual Intelligence](/getting-started/contextual-intelligence-walkthrough)** (`:8083` — Graph Explorer, [Fact Sheets](/concepts/fact-sheets), [Graphs & Reasoning](/concepts/graphs-and-reasoning), extraction controls), **[Crawl Manager](/getting-started/crawl-manager-walkthrough)** (`:8082` — managed [Crawl Jobs](/concepts/crawl-jobs)), **[Model Staging](/getting-started/model-staging-walkthrough)** (`:8090`), or **[Pipeline Serving](/getting-started/pipeline-serving-walkthrough)**. Auto-detected by CLI, MCP, and Web Chat (with one-click **Start** pills). | `kompile install <component>` ([Quickstart](/getting-started/companion-modules)) |
| **Local Runtime (`local-runtime`)** | Optional add-on for folder-local search, document OCR, portable [Knowledge Graphs](/concepts/graphs-and-reasoning), and local open-weight models — auto-configured for your machine. | `kompile install local-runtime` ([Walkthrough](/getting-started/local-runtime-walkthrough)) |
| **Full Platform (`full`)** | Optional multi-process [Kompile Server](/server/) stack (`:8080` Admin, `:8081` Chat, `:8082` Crawl Manager, `:8083` Contextual Intelligence, `:8090` Model Staging) for shared team deployments. | `install.sh --variant full` |

## Where things live (projects & folders)

Every repository or folder on your machine works as a Kompile project immediately — just run `kompile chat` or `kompile chat --web` inside it. Kompile keeps state cleanly separated in two places (explained in full in **[Anatomy of a `.kompile` Folder](/concepts/anatomy-of-a-kompile-folder)**, **[Projects](/getting-started/projects)**, and **[Configuration Reference](/configuration/)**):

- **Your personal home folder (`~/.kompile/`)**: Installed binaries, provider sign-ins, global defaults, and conversation history shared across projects.
- **Your project folder (`<repo>/.kompile/`)**: Created automatically inside each repository to scope that project's [Persistent Memory](/concepts/memory), guardrails ([The Enforcer](/concepts/enforcer) & [Hooks](/cli/hooks)), [Local Code Index](/coding/code-index), staged [Drafts](/coding/draft-workflow), and background logs.

In the **[Web Harness](/concepts/web-harness)**, you can open multiple project folders side by side and each keeps its own isolated rules and memory. See **[Projects](/getting-started/projects)** for optional `kompile.project.json` manifests and **[Disk Space & Cleanup](/concepts/gc-and-storage)** to inspect or reclaim storage anytime.

## How to navigate these docs

Every section starts with an entrypoint page that lays out the reading order for that area. Start at the top if you are new, or jump straight to the pillar you need:

| Step | Section Entrypoint | Start here when you want to… |
|---|---|---|
| **1** | **[Start Here (Quick Start)](/getting-started/)** | Install the slim `kompile` binary, run your first `kompile chat` session, learn how sessions & projects work, or compare CLI vs. Web |
| **2** | **[Quickstarts by Audience](/getting-started/quickstarts)** | Connect Kompile to **Codex**, **Claude**, **Antigravity (`agy`)**, **GitHub Copilot**, **OpenCode**, **OpenRouter**, **Fireworks**, **Together**, or **Local Models** |
| **3** | **[Hands-On Walkthroughs](/getting-started/walkthroughs)** | Follow guided builds for remote sign-in, customizing the harness with an agent, pairing peers & remote storage, building Spins, or writing Extensions & native plugins |
| **4** | **[Harness Deep Dive](/concepts/harness)** | Understand Kompile's opinionated architecture: surfaces (`CLI`, `Web`, `ACP`, mobile), **The Enforcer**, **The Judge**, subagents, monitors, memory, reasoning, skills, and cost accounting |
| **5** | **[Coding Tools](/coding/)** | Use Kompile's bounded codebase tools: language prerequisites, fail-closed **LSP** verification, local code index/graph, file context, **Draft Workflow**, and test milestones |
| **6** | **[CLI, Slash Commands & Workflows](/cli/)** | Look up `kompile` commands, interactive wizards, `/` slash commands, multi-agent `/workflow` loops, hooks, and resource policies |
| **7** | **[MCP Tools & Configuration](/mcp/)** | Wire Kompile's MCP server (`mcp-stdio`, daemon, SSE) into external agents, browse the [MCP Tool Reference](/mcp/tools), or inspect [Configuration Reference](/configuration/) |
| **8** | **[Local Models, Server & Staging](/local-models/)** | Overlay `local-runtime` for self-hosted embeddings/LLMs/OCR, run `kompile-model-staging`, or deploy the multi-process Kompile Server & Web UI |
| **9** | **[Platform & Knowledge Concepts](/concepts/)** · **[Architecture & Development](/architecture/)** | Go deep on document crawl pipelines, hybrid RAG, `.kgraph` knowledge graphs, fact sheets, persona boundaries, or building Kompile from source |

> [!TIP]
> **Using an external AI coding agent?** Point it at Kompile's public **[Agent Skill (`SKILL.md`)](/concepts/agent-skill)** (`https://getkompile.github.io/kompile/SKILL.md`) so it knows how to operate inside and configure the harness automatically.

</div>
