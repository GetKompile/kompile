---
layout: home

hero:
  name: Kompile
  text: The Enterprise Context Layer for AI That Reasons
  tagline: Native CLI harness, local knowledge graphs, hybrid RAG, and self-hosted model serving — running on your own hardware.
  image:
    light: /images/logo/kompile-logo-blue.svg
    dark: /images/logo/kompile-logo-white.svg
    alt: Kompile Logo
  actions:
    - theme: brand
      text: Get Started
      link: /getting-started/
    - theme: alt
      text: Installation & Channels
      link: /getting-started/installation
    - theme: alt
      text: View on GitHub
      link: https://github.com/GetKompile/kompile

features:
  - title: Fast CLI & Web Harness
    details: One-command install on Linux, macOS, and Windows with terminal and browser workspaces, release channels, and built-in self-update.
    link: /cli/
    linkText: Explore the CLI
  - title: Knowledge Graphs & Grounded Reasoning
    details: Crawl PDFs, codebases, Slack, Confluence, Jira, and Office docs into portable knowledge graphs (.kgraph) that verify claims using ontologies, logic, and source-backed derivation trails.
    link: /concepts/graphs-and-reasoning
    linkText: How graphs & reasoning work
  - title: MCP Tooling & Agent Passthrough
    details: Connect search, graph reasoning, semantic code indexing, and persistent memory to Claude Code, Codex, Antigravity (agy), GitHub Copilot, OpenCode, or Kompile's own agentic chat over MCP.
    link: /mcp/
    linkText: Connect your agents
  - title: Optional Local Models
    details: Use cloud APIs or subscriptions out of the box, or add local-runtime anytime to run embeddings, OCR, and open-weight LLMs directly on your own machine or across paired peers.
    link: /local-models/
    linkText: Explore local models
  - title: Modular Companion Architecture
    details: Start with the core CLI & Web Harness (:8081) and add Contextual Intelligence (:8083), Crawl Manager (:8082), Local Runtime, Model Staging (:8090), or Pipeline Serving whenever you need them.
    link: /getting-started/companion-modules
    linkText: Modular companions quickstart
  - title: Self-Updating Release Channels
    details: Track prerelease candidates by default or pin to stable releases with kompile update channel, backed by SHA-256 verification and non-blocking startup update checks.
    link: /getting-started/installation#update-an-installed-distribution
    linkText: Manage updates
---

<InstallWidget />

<div class="vp-doc" style="max-width: 820px; margin: 0 auto 48px;">

## What the Kompile harness assumes

Kompile is built around three practical assumptions about running AI agents on real codebases — and every tool, policy, and configuration layer reflects them:

- **Agents can run 24/7 — but always with live monitoring.** Long autonomous loops, background builds, and parallel [Subagents](/concepts/subagents) are first-class, backed by [Background Monitors](/concepts/monitors), automatic [Context Compaction](/concepts/compaction), model failover, cross-session [Resume](/concepts/import-and-resume), and live reconnect in the [Web Harness](/concepts/web-harness). Continuous execution is paired with continuous visibility: [Cost & Quota Tracking](/concepts/cost-estimation), [Test Milestones](/coding/test-milestones), mandatory subagent progress reports, and full [Auditing & Provenance](/concepts/auditing).
- **Assume agents will violate rules — enforce strictly, don't rely on prompts.** Prompts are guidance, not a boundary. Kompile expects an agent to eventually skip reading a file, fall back to ad-hoc shell scripts, race another worker, or overclaim a fix — so **[The Enforcer](/concepts/enforcer)** blocks violations before execution (read-before-edit, dedicated file/search/build tools, staged [Draft Workflow](/coding/draft-workflow), [Edit Coordination](/concepts/edit-coordinator-message-bus) locks, and [Resource Policies](/resource-policies)), fail-closed **[LSP Verification](/coding/lsp)** checks touched files, subagent budgets cap concurrency and spend, and **[The Judge](/concepts/judge)** audits outcomes against observed evidence.
- **Built for any size model — from small local weights to frontier leads.** Smaller and open-weight models break down fastest when forced to wade through raw shell dumps or guess project structure. Kompile's bounded coding tools ([Local Code Index](/coding/code-index), [File Context](/coding/file-context), [LSP](/coding/lsp)), target-aware [Compaction](/concepts/compaction), reusable [Skills](/concepts/skill-manager), and multi-model [Workflows](/cli/workflows) let small local models, fast open-weight APIs, and frontier reasoning models all run reliably under the exact same harness.

## What Kompile is not

Kompile is deliberately opinionated — it is built for tight, safeguarded agentic workflows, not as a thin wrapper or a blank canvas:

- **Not a single-vendor harness (Claude Code, Codex, Antigravity, etc.).** Kompile can orchestrate and inject tools into those CLIs, import and resume their transcripts, and run their models directly — without locking your workflows, memory, skills, or rules to one provider's API, quota policy, or uptime.
- **Not a "build-your-own harness" toolkit (like Pi).** Instead of handing you minimal primitives and asking you to wire your own safety rails, Kompile ships pre-built, opinionated guardrails out of the box — deterministic pre-tool enforcement, fail-closed LSP verification, draft staging, edit locks, subagent admission/budget caps, and evidence-backed judging.
- **Built to withstand sudden behavioral drift.** Model quality fluctuates in the real world — whether from silent provider cost-saving / quantization, post-compaction drift, accidental hallucinations, or reckless shell commands. Kompile's opinionated safeguards ([The Enforcer](/concepts/enforcer), [The Judge](/concepts/judge), [Auditing & Provenance](/concepts/auditing), and model failover) assume those dips will happen and keep your repository, builds, and quotas protected when they do. Read the full rationale in **[Why Kompile Is Opinionated](/concepts/opinionated-harness)**.

## Modular ways to run Kompile

| Surface | What it gives you | Start with |
| --- | --- | --- |
| **CLI & Web Harness** | Interactive terminal and browser [Web Harness](/concepts/web-harness) (`:8081`), [MCP](/mcp/) tools, agent passthrough, [LSP](/coding/lsp) & [Code Index](/coding/code-index), and self-updates — works immediately with cloud APIs, subscriptions, and local endpoints. | `install.sh` / `install.ps1` *(default)* |
| **Standalone Companions** | Add individual workspaces and services only when you need them: **[Contextual Intelligence](/getting-started/contextual-intelligence-walkthrough)** (`:8083` — Graph Explorer, [Fact Sheets](/concepts/fact-sheets), [Graphs & Reasoning](/concepts/graphs-and-reasoning), extraction controls), **[Crawl Manager](/getting-started/crawl-manager-walkthrough)** (`:8082` — managed [Crawl Jobs](/concepts/crawl-jobs)), **[Model Staging](/getting-started/model-staging-walkthrough)** (`:8090`), or **[Pipeline Serving](/getting-started/pipeline-serving-walkthrough)**. Auto-detected by CLI, MCP, and Web Chat. | `kompile install <component>` ([Quickstart](/getting-started/companion-modules)) |
| **Local Runtime (`local-runtime`)** | Optional add-on for folder-local search, document OCR, portable [Knowledge Graphs](/concepts/graphs-and-reasoning), and local open-weight models — auto-configured for your machine. | `kompile install local-runtime` ([Walkthrough](/getting-started/local-runtime-walkthrough)) |
| **Full Platform (`full`)** | Optional multi-process [Kompile Server](/server/) stack (`:8080` Admin, `:8081` Chat, `:8082` Crawl Manager, `:8083` Contextual Intelligence, `:8090` Model Staging) for shared team deployments. | `install.sh --variant full` |

## Where things live (projects & folders)

Every repository or folder on your machine works as a Kompile project immediately — just run `kompile chat` or `kompile chat --web` inside it. Kompile keeps state cleanly separated in two places (explained in full in **[Projects](/getting-started/projects)** and **[Configuration Reference](/configuration/)**):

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
