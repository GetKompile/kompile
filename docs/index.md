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
  - title: Modular Persona Architecture
    details: Start lean with the backend-agnostic cli-harness and overlay local-runtime, kompile-server, kompile-chat, or kompile-crawl-manager only when you need them.
    link: /architecture/app-persona-boundary
    linkText: Architecture overview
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

## Three ways to run Kompile

| Surface | What it gives you | Start with |
| --- | --- | --- |
| **Slim CLI Harness (`cli-harness`)** | Native `kompile` binary, interactive AI chat, MCP stdio tools, agent passthrough, and self-updates — **no Java, GPU drivers, or chip classifiers required**. | `install.sh` / `install.ps1` (default) |
| **Local ML Runtime (`local-runtime`)** | Optional overlay that adds local embeddings, dense search, and graph reasoning on your own CPU/GPU. | `kompile install local-runtime` |
| **Full Platform (`full` / GPU variants)** | Optional multi-process server stack (`kompile-server`, `kompile-chat`, `kompile-crawl-manager`, `kompile-model-staging`) with a bundled Java runtime. | `install.sh --variant full` |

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

## Next steps

- New to Kompile? Read **[How a Kompile Session Works](/getting-started/how-it-works)** (`kompile chat` → setup wizard → turn loop), **[Standard Daily Workflow](/getting-started/daily-workflow)** (project init, watching quota & costs, creating skills, and controlling subagents), follow **[Customizing the Harness Using an Agent](/getting-started/customize-harness-with-agent)** to configure guardrails, hooks, roles, and budgets conversationally, or give any agent the public **[Agent Skill (`SKILL.md`)](/concepts/agent-skill)** (`https://getkompile.github.io/kompile/SKILL.md`) so it knows how to act in and configure the harness.
- Deciding between terminal and browser? Start with **[CLI vs. Web Harness](/getting-started/cli-vs-web)** to compare `kompile chat` and `kompile chat --web` side by side, follow **[Starting an Agent & Remote Sign-In Walkthroughs](/getting-started/agent-walkthroughs)**, walk through **[Connecting Two Peers & Remote Storage](/getting-started/peer-walkthroughs)** for multi-machine memories, transcripts, and tools, or package your own persona with **[Building a Kompile Spin](/getting-started/spin-walkthrough)** (extensions, custom tools, and `kompile spin`).
- Pick a tailored **[Quickstart by Audience](/getting-started/quickstarts)** for **[Codex](/getting-started/codex)**, **[Claude](/getting-started/claude)**, **[Antigravity (`agy`)](/getting-started/antigravity)**, **[GitHub Copilot](/getting-started/github-copilot)**, **[OpenCode](/getting-started/opencode)**, **[OpenRouter](/getting-started/openrouter)**, **[Fireworks AI](/getting-started/fireworks)**, or **[Together AI](/getting-started/together)**.
- Follow the **[Quick Start](/getting-started/)** to initialize a project, ingest documents, and start chatting.
- Read the **[Harness Deep Dive](/concepts/opinionated-harness)** to understand Kompile's opinionated design: **[CLI Harness (TUI & Config)](/concepts/cli-harness)**, **[How the Chat REPL Works](/concepts/chat-repl)**, **[Web Harness](/concepts/web-harness)**, **[ACP v1 (Server & Client)](/concepts/acp)**, **[Installable Client Harnesses](/concepts/installable-harnesses)**, **[Embeddable Mobile Harness (C ABI)](/concepts/mobile-embeddable-harness)**, **[Import & Resume](/concepts/import-and-resume)**, **[Peers & Sources](/concepts/peers-and-sources)**, **[Edit Coordinator & Message Bus](/concepts/edit-coordinator-message-bus)**, **[Monitors & Reactive Wake-Ups](/concepts/monitors)**, **[Persistent Memory](/concepts/memory)**, **[Graphs & Grounded Reasoning](/concepts/graphs-and-reasoning)**, **[The Enforcer](/concepts/enforcer)**, **[The Judge](/concepts/judge)**, **[Reminders](/concepts/reminders)**, **[Subagents](/concepts/subagents)**, **[Skills & Skill Manager](/concepts/skill-manager)**, **[Auditing](/concepts/auditing)**, **[Security & Permissions](/concepts/security-and-permissions)**, and **[Cost & Quota Estimation](/concepts/cost-estimation)**.
- Explore Kompile's **[Coding Tools](/coding/)**: **[LSP & Edit Verification Gate](/coding/lsp)**, **[Local Code Index & Code Graph](/coding/code-index)**, **[Languages & Required Tools](/coding/languages)**, **[File Context, Notes & Activity](/coding/file-context)**, **[Draft Workflow](/coding/draft-workflow)**, and **[Automatic Test Milestones](/coding/test-milestones)**.
- Run models on your own hardware with **[Local Models & `local-runtime`](/local-models/)**, see **[How the Local Runtime Works](/local-models/runtime-architecture)** (platform spins, DSP, compilers), and explore **[Embeddings, Serving & Pipelines](/local-models/workloads)**.
- Review **[Installation & Updates](/getting-started/installation)** for release channels (`prerelease` / `stable`), Windows PowerShell installs, and air-gapped mirrors.
- Explore **[Slash Commands (`/`)](/cli/slash-commands)** and **[Interactive Workflows](/cli/workflows)** for workflow teams, subagent delegation, loops, judge audits, and resource policies.
- Extend Kompile with **[Building & Managing Extensions](/getting-started/extension-walkthrough)** (default built-in extensions, custom process packages, and Java Plugin SPI) or browse the **[Extensions & Plugins Reference](/cli/extensions)** (custom MCP servers, declarative JSON tools, skills, roles, hooks, and spins).
- Understand **[How the MCP Server Works](/mcp/server-architecture)** (`mcp-stdio`, shared daemon, SSE/Streamable HTTP, profiles, schema compaction, and Enforcer middleware), and browse the **[MCP Tool Reference](/mcp/tools)** and **[Configuration Reference](/configuration/)** to wire Kompile into Claude Code, Codex, Antigravity (`agy`), OpenCode, or your own agents.

</div>
