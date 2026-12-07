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
  - title: Fast Native CLI Harness
    details: Ships as a single self-contained native binary (Linux, macOS, Windows) with portable JVM fallback, zero-flag installation, release channels, and built-in self-update.
    link: /cli/
    linkText: Explore the CLI
  - title: Knowledge Graphs & Grounded Reasoning
    details: Crawl PDFs, codebases, Slack, Confluence, Jira, and Office docs into portable .kgraph knowledge graphs with OWL-RL/fuzzy types, Datalog, PSL, MEBN, KGE, and verifiable derivation trails.
    link: /concepts/graphs-and-reasoning
    linkText: How graphs & reasoning work
  - title: MCP Tooling & Agent Passthrough
    details: Inject RAG search, graph reasoning, semantic code index, and persistent memory into Claude Code, Codex, Antigravity (agy), GitHub Copilot, OpenCode, or Kompile's own agentic chat.
    link: /mcp/
    linkText: Connect your agents
  - title: Optional Local Models & GPU Acceleration
    details: Not needed for cloud or API coding — optionally overlay local-runtime to run embeddings, OCR, and LLMs on your own hardware (CPU, Apple Silicon, NVIDIA CUDA, AMD ROCm/ZLUDA, or Vulkan) or share GPU models over kompile-peer.
    link: /local-models/
    linkText: Explore local models
  - title: Modular Companion Architecture
    details: Start lean with the backend-agnostic cli-harness (:8081 slim web chat) and overlay contextual-intelligence (:8083), crawl-manager (:8082), local-runtime, model-staging (:8090), pipeline-serving, or kompile-server (:8080) only when you need them.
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

- **Agents can run 24/7 — but always with live monitoring.** Long autonomous loops, background builds, and parallel subagents are first-class (`process` wake-up monitors, `/auto-compact`, `/model failover`, `kompile resume-all`, and bounded SSE reconnect in the [Web Harness](/concepts/web-harness)). Continuous execution is paired with continuous visibility: `/usage`, `/cost`, `/subagent-breakdown`, `/test-milestones`, mandatory subagent `progress` reports, and full [Auditing & Provenance](/concepts/auditing).
- **Assume agents will violate rules — enforce strictly, don't rely on prompts.** Prompts are guidance, not a boundary. Kompile expects an agent to eventually skip reading a file, fall back to ad-hoc shell scripts, race another worker, or overclaim a fix — so **[The Enforcer](/concepts/enforcer)** blocks violations mechanically before execution (read-before-edit, dedicated file/search/build tools, [Draft Workflow](/coding/draft-workflow) over ad-hoc overlays, `edit_coordinator` locks, resource-policy lanes), **`lsp action=check`** fails closed on touched files, **`/subagent-config`** enforces hard concurrency/model/spend caps, and **[The Judge](/concepts/judge)** audits outcomes against observed evidence.
- **Built for any size model — from small local weights to frontier leads.** Smaller and open-weight models break down fastest when forced to wade through raw shell dumps or guess project structure. Kompile's bounded coding tools ([Local Code Index](/coding/code-index), [File Context](/coding/file-context), [LSP](/coding/lsp)), target-aware compaction, reusable [Skills](/concepts/skill-manager) & cached scripts, and `/workflow` role routing let small local models (`kompile-local`), fast open-weight APIs, and frontier reasoning models all run reliably under the exact same harness.

## What Kompile is not

Kompile is deliberately opinionated — it is built for tight, safeguarded agentic workflows, not as a thin wrapper or a blank canvas:

- **Not a single-vendor harness (Claude Code, Codex, Antigravity, etc.).** Kompile can orchestrate and inject tools into those CLIs, import and resume their transcripts, and run their models directly — without locking your workflows, memory, skills, or rules to one provider's API, quota policy, or uptime.
- **Not a "build-your-own harness" toolkit (like Pi).** Instead of handing you minimal primitives and asking you to wire your own safety rails, Kompile ships pre-built, opinionated guardrails out of the box — deterministic pre-tool enforcement, fail-closed LSP verification, draft staging, edit locks, subagent admission/budget caps, and evidence-backed judging.
- **Built to withstand sudden behavioral drift.** Model quality fluctuates in the real world — whether from silent provider cost-saving / quantization, post-compaction drift, accidental hallucinations, or reckless shell commands. Kompile's opinionated safeguards ([The Enforcer](/concepts/enforcer), [The Judge](/concepts/judge), [Auditing & Provenance](/concepts/auditing), and `/model failover`) assume those dips will happen and keep your repository, builds, and quotas protected when they do. Read the full rationale in **[Why Kompile Is Opinionated](/concepts/opinionated-harness)**.

## Modular ways to run Kompile

| Surface | What it gives you | Start with |
| --- | --- | --- |
| **Slim CLI & Web Harness (`cli-harness`)** | Native `kompile` binary (or portable `any` JVM), interactive terminal & slim Web Chat (`:8081`), MCP stdio tools, agent passthrough, and self-updates — **no Java, GPU drivers, or chip classifiers required**. | `install.sh` / `install.ps1` *(default)* |
| **Standalone Companions (`contextual-intelligence`, `crawl-manager`, `model-staging`, `pipeline-serving`)** | Overlay only what you need onto `cli-harness`: **Contextual Intelligence** (`:8083` Graph Explorer, Fact Sheets, GraphRAG QA, OWL RL entailment, extraction controls), **Crawl Manager** (`:8082` crawl pool & `:8096` graph authority), **Model Staging** (`:8090`), or **Pipeline Serving**. Auto-detected by CLI, MCP, and Web Chat. | `kompile install <component>` ([Quickstart](/getting-started/companion-modules)) |
| **Local ML Runtime (`local-runtime`)** | Optional hardware-matched overlay that adds folder-local embeddings, dense search, OCR/VLMs, `.kgraph` reasoning, and local GGUF LLMs on your own CPU/GPU. | `kompile install local-runtime` |
| **Full Platform (`full` / GPU variants)** | Optional multi-process server stack (`kompile-server :8080`, `kompile-chat :8081`, `kompile-crawl-manager :8082`, `kompile-contextual-intelligence :8083`, `kompile-model-staging :8090`) with a bundled Java runtime. | `install.sh --variant full` |

### Do I need to care about hardware classifiers (`cuda`, `zluda`, `avx2`, `mps`, …)?

**If you just want to download the coding harness and write code: no.** The default `cli-harness` download only matches your OS and CPU architecture (`linux-x86_64`, `macosx-arm64`, `windows-x86_64`, or portable `any` JVM fallback) and works immediately with cloud APIs, subscriptions (Claude, Codex, Copilot, OpenRouter, etc.), passthrough CLIs, and external local endpoints (Ollama, vLLM, LM Studio).

Hardware classifiers only apply when you opt into **`local-runtime`** or **`full`** distributions to run Eclipse DL4J / ND4J models directly on your machine's hardware:

| Classifier family | What it is | When you need it |
| --- | --- | --- |
| **None (`cli-harness`)** | OS + arch only (`linux-x86_64`, `macosx-arm64`, `windows-x86_64`) | **Default for coding.** Cloud/API models, subscriptions, passthrough CLIs, MCP tools, LSP, and code index. |
| **CPU (`base`, `avx2`, `avx512`, `onednn`, `armcompute`, `compile`)** | CPU SIMD (`AVX2`/`AVX-512`), Intel oneDNN / ARM Compute kernels, and graph compilation | Running local embeddings or models on machines without a dedicated GPU. |
| **NVIDIA GPU (`cuda-12.9`, `-cudnn`, `-compile`)** | Native NVIDIA CUDA 12.9 compute backend | Local GPU inference, OCR, and embeddings on NVIDIA cards. |
| **AMD GPU (`zluda-rocm-*`)** | [ZLUDA](https://github.com/vosen/ZLUDA) translation layer over AMD ROCm (`rocm-7.2.4` / `rocm-10.0.0`) | Running Kompile's CUDA compute backend on AMD Radeon / Instinct GPUs. |
| **Apple Silicon & Vulkan (`mps`, `vulkan`)** | Apple Metal Performance Shaders (`macosx-arm64-mps`) or cross-vendor Vulkan compute | Local GPU acceleration on Apple Silicon Macs or Vulkan-capable GPUs (Linux, Windows, Android). |
| **Mobile & Specialized (`android-arm64`, `hexagon`, `tpu`)** | Android ARM64, Qualcomm Hexagon NPU, and Google TPU backends | Mobile APKs / embeddable libraries or dedicated accelerator hosts. |

You rarely need to pick a classifier by hand — `kompile install local-runtime` detects your platform automatically, and you can see the full matrix in **[Local Models & `local-runtime`](/local-models/)** and **[Installation & Updates](/getting-started/installation)**.

## How projects work

Every repository works as a Kompile project out of the box — just run `kompile chat` or `kompile chat --web` inside any folder. Kompile scopes memory (`.kompile/memory/`), guardrails (`enforcer-config.json`, `resource-policy.json`, `hooks.json`), LSP compile databases (`lsp-check.json`), staged drafts (`.kompile/drafts.git`), and process logs per project while inheriting defaults from `~/.kompile/`, and lets you work across multiple repositories concurrently in the **[Web Harness](/concepts/web-harness)**. Add an optional `kompile.project.json` manifest with `kompile project init` when tracking document corpora, crawl profiles, or `kompile-app` services — see **[Projects](/getting-started/projects)** and **[Disk Space & GC (`/gc`)](/concepts/gc-and-storage)**.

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
