---
layout: home

hero:
  name: Kompile
  text: Structured Execution & Reasoning for Any AI Agent
  tagline: Keep Claude Code, Codex, OpenCode, or local models — give smaller and mixed models mechanical guardrails, shared memory, and verifiable reasoning over messy real-world data.
  image:
    light: /images/logo/kompile-logo-blue.svg
    dark: /images/logo/kompile-logo-white.svg
    alt: Kompile Logo
  actions:
    - theme: brand
      text: Get Started
      link: /getting-started/
    - theme: alt
      text: Why Kompile (vs. Alternatives)
      link: /concepts/why-kompile
    - theme: alt
      text: Messy Data & Reasoning
      link: /getting-started/data-wrangling-and-logistics
    - theme: alt
      text: View on GitHub
      link: https://github.com/GetKompile/kompile

features:
  - title: Keep Your Existing Agents — Add Structure
    details: Plug into Claude Code, Codex, Antigravity (agy), Copilot, or OpenCode over MCP or bidirectional Web Harness chat — unifying memory, transcripts, and guardrails without ripping out your daily driver.
    link: /concepts/why-kompile
    linkText: Compare with harnesses & MCP gateways
  - title: Consistent Execution for Smaller & Mixed Models
    details: Less sophisticated, cheaper, and local models break down without structure. Mechanical Enforcer rules, bounded tools, fail-closed checks, failover ladders, and Judge verification keep every model consistent.
    link: /concepts/opinionated-harness
    linkText: Why Kompile is opinionated
  - title: Built for Messy Data & Ambiguous Types
    details: The less crowded frontier — wrangle product catalogs, invoices, supplier spreadsheets, PDFs, and PIM/ERP exports by reconciling fuzzy types, running multi-hop reasoning, and leaving walkable proof traces.
    link: /getting-started/data-wrangling-and-logistics
    linkText: Wrangle messy data & catalogs
  - title: Viable, Governed Agentic Coding
    details: Run solo or 24/7 team coding loops with staged reviewable Drafts, per-agent Diff Index attribution, fail-closed LSP verification, file edit locks, resource lanes, and automatic test milestones.
    link: /getting-started/software-factories
    linkText: Explore governed coding
  - title: Local-First Multi-Machine Federation
    details: An open-source, self-hosted alternative to cloud sandboxes and closed enterprise platforms — pair laptops, build boxes, and GPU workstations over pinned-TLS peers with remote logs and shared models.
    link: /concepts/peers-and-sources
    linkText: Explore peers & sources
  - title: Separate Modular Apps, One Shared Runtime
    details: Start slim with the CLI & Web Harness (:8081), then add only the apps you need — Contextual Intelligence (:8083), Crawl Manager (:8082), Coding Tools (:8084), Local Runtime, or Model Staging (:8090).
    link: /getting-started/companion-modules
    linkText: Modular companions quickstart
---

<InstallWidget />

<div class="vp-doc" style="max-width: 820px; margin: 0 auto 48px;">

## Start without replacing your existing harness

Coding agents are a crowded space, and you shouldn't have to abandon Claude Code, Codex, OpenCode, or Antigravity just to get consistent guardrails, shared memory, or multi-machine coordination. Kompile is an **open-source, local-first execution & reasoning workbench** you can adopt in stages:

1. **Plug into the agents you already use (zero switching cost):** Attach Kompile over [MCP](/mcp/) or open your existing external CLI sessions bilaterally in the [Web Harness](/concepts/web-harness) (`kompile chat --web`). Every agent immediately shares one `.kompile/` folder for [Persistent Memory](/concepts/memory), [Enforcer](/concepts/enforcer) guardrails, [Diff Index](/coding/diff-index), fail-closed [LSP Checks](/coding/lsp), and cross-machine [Peers & Sources](/concepts/peers-and-sources).
2. **Make smaller, cheaper, and local models dependable:** Frontier models aren't the only way to ship. Kompile gives less sophisticated and open-weight models bounded tools ([Local Code Index](/coding/code-index), [File Context](/coding/file-context), [Draft Workflow](/coding/draft-workflow)), target-aware [Compaction](/concepts/compaction), model failover, and deterministic pre-tool rules so you get consistent behavior across multiple models instead of prompt-luck.
3. **Tackle messy real-world data with verifiable reasoning:** Where plain search and prompt-only loops fail on ambiguous records, add **[Contextual Intelligence](/getting-started/contextual-intelligence-walkthrough)** (`:8083`) and **[Crawl Manager](/getting-started/crawl-manager-walkthrough)** (`:8082`) to sort fuzzy types, run multi-hop reasoning across catalogs, invoices, PDFs, and ERPs, and inspect walkable proof traces.

*(Not an IT/SecOps MCP proxy like Obot, Mintive, or ToolHive — Kompile sits inside your agent's working loop and data layer to make models reliable, and works cleanly behind any enterprise gateway. Read the full comparison: **[Why Kompile (vs. Harnesses, Software Factories & MCP Gateways)](/concepts/why-kompile)**.)*

## Two distinct workloads — served by separate modular apps

Instead of cramming a coding CLI, a diff reviewer, a document crawler, and a knowledge-graph studio into one bloated monolith, Kompile pairs **one slim execution harness** with **purpose-built companion apps**:

### 1. Messy Data, Ambiguous Types & Verifiable Reasoning *(Contextual Intelligence + Crawl Manager)*
Real operational data is never clean. Across **e-commerce storefronts, marketplaces, logistics & supply chains, procurement, manufacturing BOMs, invoices & AP/AR ledgers, payment transaction streams, and any system packed with thousands of items or records** — spanning vendor spreadsheets, PIM/ERP exports, product catalogs, bank feeds, PDF invoices, compliance docs, and email threads — plain keyword or vector search breaks when **types are ambiguous, overlapping, or inconsistently named** across systems.

Kompile equips agents with a portable knowledge graph (`.kgraph`) and structured reasoning tools:

- **Sort through ambiguous types first:** Combine [Type Schemas, Ontologies & Fuzzy Types](/concepts/ontologies-and-type-schemas) and [Ontology Governance & Interchange](/concepts/ontology-governance-and-interchange) with entity resolution so duplicate listings, vendor aliases, and revised invoices merge cleanly and multi-category items carry graded memberships rather than being silently misclassified.
- **Run multi-hop reasoning across linked records:** Walk linked entities and rules (such as product/SKU → bundle → fulfillment zone → shipping policy, or PO → vendor invoice → credit memo → bank settlement) using [Knowledge Graphs & Grounded Reasoning](/concepts/graphs-and-reasoning).
- **Leave walkable reasoning traces so every agent shows its references:** Every deduction produces an inspectable [Reasoning Trace](/concepts/reasoning-traces) — rules fired, calculations, observed source facts, supporting vs. rebutting evidence, and explicit missing-data gaps.

Read the playbook: **[Large-Scale Data Wrangling & High-Volume Catalogs](/getting-started/data-wrangling-and-logistics)**, **[SKUs, Logistics & Type Hierarchies](/getting-started/sku-catalog-type-hierarchies)**, or **[Worked Examples & Test Cases](/getting-started/worked-examples)**.

### 2. Consistent, Governed Agentic Coding *(CLI & Web Harness + Coding Tools)*
Because Kompile already coordinates tools, memory, and execution across models, it is also a complete local-first workbench for solo developers and 24/7 software teams — running Claude, Codex, Antigravity (`agy`), GitHub Copilot, OpenCode, open-weight APIs, and local models across your own machines:

- **Mechanical execution control:** [The Enforcer](/concepts/enforcer) blocks rule violations before tools run, [Edit Coordination](/concepts/edit-coordinator-message-bus) prevents concurrent workers from colliding, [Resource Policies](/resource-policies) serialize heavy builds, and [Subagent](/concepts/subagents) budgets cap concurrency and spend.
- **Reviewable, attributable code changes:** Stage agent edits cleanly in [Draft Workflow](/coding/draft-workflow) before touching the working tree, inspect every edit by agent and model in [Diff Index](/coding/diff-index) (or the dedicated **[Coding Tools `:8084`](/getting-started/companion-modules)** diff UI), verify touched files with fail-closed [LSP Checks](/coding/lsp), and track real [Test Milestones](/coding/test-milestones).
- **Always-on supervision across machines:** Pair [Background Monitors](/concepts/monitors), automatic [Context Compaction](/concepts/compaction), model failover, remote mTLS peer logs, and resilient reconnect in the [Web Harness](/concepts/web-harness) — all self-hosted on your own hardware.

Read the playbook: **[24/7 Software Factories](/getting-started/software-factories)**.

## Why mechanical rails matter across multiple models

Kompile is built around three practical assumptions:

- **Less sophisticated models need structure; frontier models still drift.** Whether you are routing tasks to smaller local/open-weight models to save cost or running frontier models on long autonomous loops, prompts alone are guidance — not a boundary. **[The Enforcer](/concepts/enforcer)**, **[Draft Workflow](/coding/draft-workflow)**, fail-closed **[LSP Verification](/coding/lsp)**, **[The Judge](/concepts/judge)**, and **[Reasoning Traces](/concepts/reasoning-traces)** enforce consistency mechanically across every model in your fleet.
- **Local-first & sovereign by default — no mandatory cloud sandbox.** Run across your own laptops, build servers, and GPU boxes over pinned-TLS [Peers & Sources](/concepts/peers-and-sources) with everything stored as inspectable files under [`.kompile/`](/concepts/anatomy-of-a-kompile-folder).
- **Not locked to one vendor or one minimal loop.** Unlike single-vendor CLIs, thin worktree wrappers, or blank-slate toolkits that leave you wiring your own guardrails, Kompile ships pre-built operational safeguards out of the box while keeping your existing agents and subscriptions first-class. Read **[Why Kompile Is Opinionated](/concepts/opinionated-harness)** and **[Why Kompile (vs. Alternatives)](/concepts/why-kompile)**.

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
