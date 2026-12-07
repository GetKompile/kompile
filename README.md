<p align="center">
  <a href="https://getkompile.github.io/kompile/">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="docs/public/images/logo/kompile-logo-white.svg" />
      <source media="(prefers-color-scheme: light)" srcset="docs/public/images/logo/kompile-logo-blue.svg" />
      <img alt="Kompile" src="docs/public/images/logo/kompile-logo-blue.svg" width="220" />
    </picture>
  </a>
</p>

<h1 align="center">Kompile</h1>

<p align="center">
  <strong>The Enterprise Context Layer for AI That Reasons</strong><br />
  Native CLI harness, local knowledge graphs, hybrid RAG, and self-hosted model serving — running on your own hardware.
</p>

<p align="center">
  <a href="https://github.com/GetKompile/kompile/actions/workflows/release.yml"><img src="https://github.com/GetKompile/kompile/actions/workflows/release.yml/badge.svg" alt="Release" /></a>
  <a href="https://github.com/GetKompile/kompile/actions/workflows/pages.yml"><img src="https://github.com/GetKompile/kompile/actions/workflows/pages.yml/badge.svg" alt="Docs" /></a>
  <a href="https://github.com/GetKompile/kompile/actions/workflows/release-contracts.yml"><img src="https://github.com/GetKompile/kompile/actions/workflows/release-contracts.yml/badge.svg" alt="Release Contracts" /></a>
  <a href="https://github.com/GetKompile/kompile/releases"><img src="https://img.shields.io/github/v/release/GetKompile/kompile?include_prereleases&label=release" alt="Latest Release" /></a>
  <a href="https://www.apache.org/licenses/LICENSE-2.0"><img src="https://img.shields.io/badge/license-Apache%202.0-blue.svg" alt="Apache-2.0 License" /></a>
</p>

<p align="center">
  <a href="https://getkompile.github.io/kompile/"><strong>Get Started (Docs)</strong></a> ·
  <a href="https://getkompile.github.io/kompile/getting-started/installation">Installation &amp; Channels</a> ·
  <a href="https://getkompile.github.io/kompile/getting-started/quickstarts">Quickstarts</a> ·
  <a href="https://getkompile.github.io/kompile/getting-started/walkthroughs">Walkthroughs</a> ·
  <a href="https://getkompile.github.io/kompile/concepts/harness">Harness Deep Dive</a> ·
  <a href="https://getkompile.github.io/kompile/SKILL.md">Agent Skill (<code>SKILL.md</code>)</a> ·
  <a href="https://github.com/GetKompile/kompile/releases">Releases</a>
</p>

---

## For End Users: Install & Use

Kompile installs by default as a slim, backend-agnostic **`cli-harness`** — **no Java runtime, GPU drivers, or hardware classifiers required**.

### 1. Install

**macOS & Linux**
```bash
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash
```

**Windows (PowerShell)**
```powershell
irm https://raw.githubusercontent.com/GetKompile/kompile/main/install.ps1 | iex
```

### 2. Run your first session

```bash
kompile onboard          # Interactive wizard: detect CLIs, configure auth, import chats, pair peers
kompile chat             # Terminal coding harness inside any repository
kompile chat --web       # Multi-project Web Harness UI in your browser
```

Inside `kompile chat`, type `/` to open tab completion and numbered interactive wizards (`/auth`, `/model`, `/enforcer`, `/judge`, `/gateway`, `/workflow`, `/sources`, `/gc`).

### 3. Connect your existing agent or provider

- **Coding agents & subscriptions:** [Codex](https://getkompile.github.io/kompile/getting-started/codex) · [Claude](https://getkompile.github.io/kompile/getting-started/claude) · [Antigravity (`agy`)](https://getkompile.github.io/kompile/getting-started/antigravity) · [GitHub Copilot](https://getkompile.github.io/kompile/getting-started/github-copilot) · [OpenCode](https://getkompile.github.io/kompile/getting-started/opencode)
- **Inference routers & open-weight APIs:** [OpenRouter](https://getkompile.github.io/kompile/getting-started/openrouter) · [Fireworks AI](https://getkompile.github.io/kompile/getting-started/fireworks) · [Together AI](https://getkompile.github.io/kompile/getting-started/together)
- **Modular companion apps (optional overlays):** `kompile install contextual-intelligence` (`:8083` Graph Explorer, Fact Sheets, GraphRAG QA, OWL RL), `kompile install crawl-manager` (`:8082`), `kompile install model-staging` (`:8090`), `kompile install pipeline-serving` — see [Modular Companion Apps](https://getkompile.github.io/kompile/getting-started/companion-modules)
- **Self-hosted local models (optional overlay):** `kompile install local-runtime` — auto-detects CPU/GPU backend; see [Local Models](https://getkompile.github.io/kompile/local-models/)
- **Full multi-process platform (optional):** `curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash -s -- --variant full`

### 4. Stay updated

```bash
kompile update                    # Self-update with SHA-256 verification
kompile update channel stable     # Pin to stable releases (default tracks prerelease candidates)
kompile doctor                    # Verify installation, PATH, and configured backends
```

> **Using an external AI coding agent?** Point it at Kompile's public **[Agent Skill (`SKILL.md`)](https://getkompile.github.io/kompile/SKILL.md)** (`https://getkompile.github.io/kompile/SKILL.md`) so it knows how to operate inside and configure the harness automatically.

---

## Key Capabilities

| Feature | What you get | Guide |
|---|---|---|
| **Fast Native CLI Harness** | Single self-contained native binary (Linux, macOS, Windows) with portable JVM fallback, zero-flag installation, release channels, and built-in self-update | [Explore the CLI](https://getkompile.github.io/kompile/cli/) |
| **Knowledge Graphs & Grounded Reasoning** | Crawl PDFs, codebases, Slack, Confluence, Jira, and Office docs into portable `.kgraph` knowledge graphs with OWL-RL/fuzzy types, Datalog, PSL, MEBN, KGE, and verifiable derivation trails | [Graphs & Reasoning](https://getkompile.github.io/kompile/concepts/graphs-and-reasoning) |
| **MCP Tooling & Agent Passthrough** | Inject RAG search, graph reasoning, semantic code index, fail-closed LSP checks, `diff_index`, and persistent memory into Claude Code, Codex, Antigravity (`agy`), Copilot, OpenCode, or Kompile's own agentic chat | [Connect your agents](https://getkompile.github.io/kompile/mcp/) |
| **Optional Local Models & GPU Acceleration** | Not needed for cloud/API coding — optionally overlay `local-runtime` to run embeddings, OCR, and LLMs on your own hardware (CPU, Apple Silicon, NVIDIA CUDA, AMD ROCm/ZLUDA, or Vulkan) or share GPU models over `kompile-peer` | [Explore local models](https://getkompile.github.io/kompile/local-models/) |
| **Modular Companion Architecture** | Start lean with the backend-agnostic `cli-harness` (`:8081` slim web chat) and overlay `contextual-intelligence` (`:8083`), `crawl-manager` (`:8082`), `local-runtime`, `model-staging` (`:8090`), `pipeline-serving`, or `kompile-server` (`:8080`) only when you need them | [Modular companions quickstart](https://getkompile.github.io/kompile/getting-started/companion-modules) |
| **Self-Updating Release Channels** | Track `prerelease` candidates by default or pin to `stable` with `kompile update channel`, backed by SHA-256 verification and non-blocking startup update checks | [Manage updates](https://getkompile.github.io/kompile/getting-started/installation#update-an-installed-distribution) |

---

## Modular Ways to Run Kompile

| Surface | What it gives you | Start with |
|---|---|---|
| **Slim CLI & Web Harness (`cli-harness`)** | Native `kompile` binary (or portable `any` JVM), interactive terminal & slim Web Chat (`:8081`), MCP stdio tools, agent passthrough, LSP/code-index, and self-updates — **no Java, GPU drivers, or chip classifiers required** | `install.sh` / `install.ps1` *(default)* |
| **Standalone Companions** | Overlay individual apps onto `cli-harness`: **Contextual Intelligence** (`:8083` Graph Explorer, Fact Sheets, GraphRAG QA, OWL RL, extraction controls), **Crawl Manager** (`:8082`), **Model Staging** (`:8090`), or **Pipeline Serving** — auto-detected by CLI, MCP, and Web Chat | `kompile install <component>` ([Quickstart](https://getkompile.github.io/kompile/getting-started/companion-modules)) |
| **Local ML Runtime (`local-runtime`)** | Optional hardware-matched overlay that adds folder-local embeddings, dense search, OCR/VLMs, `.kgraph` reasoning, and local GGUF LLMs on your own CPU/GPU | `kompile install local-runtime` |
| **Full Platform (`full` / GPU variants)** | Optional multi-process server stack (`kompile-server :8080`, `kompile-chat :8081`, `kompile-crawl-manager :8082`, `kompile-contextual-intelligence :8083`, `kompile-model-staging :8090`) with a bundled Java runtime | `install.sh --variant full` |

### Do I need to care about hardware classifiers (`cuda`, `zluda`, `avx2`, `mps`, …)?

**If you just want to download the coding harness and write code: no.** The default `cli-harness` download only matches your OS and CPU architecture (`linux-x86_64`, `macosx-arm64`, `windows-x86_64`, or portable `any` JVM fallback) and works immediately with cloud APIs, subscriptions, passthrough CLIs, and external local endpoints (Ollama, vLLM, LM Studio).

Hardware classifiers only apply when opting into **`local-runtime`** or **`full`** to run Eclipse DL4J / ND4J compute directly on your machine:

| Classifier family | What it is | When you need it |
|---|---|---|
| **None (`cli-harness`)** | OS + arch only (`linux-x86_64`, `macosx-arm64`, `windows-x86_64`) | **Default for coding.** Cloud/API models, subscriptions, passthrough CLIs, MCP tools, LSP, and code index. |
| **CPU (`base`, `avx2`, `avx512`, `onednn`, `armcompute`, `compile`)** | CPU SIMD (`AVX2`/`AVX-512`), Intel oneDNN / ARM Compute kernels, and graph compilation | Running local embeddings or models on machines without a dedicated GPU. |
| **NVIDIA GPU (`cuda-12.9`, `-cudnn`, `-compile`)** | Native NVIDIA CUDA 12.9 compute backend | Local GPU inference, OCR, and embeddings on NVIDIA cards. |
| **AMD GPU (`zluda-rocm-*`)** | [ZLUDA](https://github.com/vosen/ZLUDA) translation layer over AMD ROCm (`rocm-7.2.4` / `rocm-10.0.0`) | Running Kompile's CUDA compute backend on AMD Radeon / Instinct GPUs. |
| **Apple Silicon & Vulkan (`mps`, `vulkan`)** | Apple Metal Performance Shaders (`macosx-arm64-mps`) or cross-vendor Vulkan compute | Local GPU acceleration on Apple Silicon Macs or Vulkan-capable GPUs (Linux, Windows, Android). |
| **Mobile & Specialized (`android-arm64`, `hexagon`, `tpu`)** | Android ARM64, Qualcomm Hexagon NPU, and Google TPU backends | Mobile APKs / embeddable libraries or dedicated accelerator hosts. |

---

## What the Kompile Harness Assumes

Kompile is built around three practical assumptions about running AI agents on real codebases:

- **Agents can run 24/7 — but always with live monitoring.** Long autonomous loops, background builds, and parallel subagents are first-class (`process` wake-up monitors, `/auto-compact`, `/model failover`, `kompile resume-all`, and bounded SSE reconnect in the [Web Harness](https://getkompile.github.io/kompile/concepts/web-harness)), paired with continuous visibility (`/usage`, `/cost`, `/subagent-breakdown`, `/test-milestones`, mandatory subagent `progress` reports, and [Auditing & Provenance](https://getkompile.github.io/kompile/concepts/auditing)).
- **Assume agents will violate rules — enforce strictly, don't rely on prompts.** Prompts are guidance, not a boundary. **[The Enforcer](https://getkompile.github.io/kompile/concepts/enforcer)** blocks violations mechanically before execution (read-before-edit, dedicated file/search/build tools, [Draft Workflow](https://getkompile.github.io/kompile/coding/draft-workflow), `edit_coordinator` locks, resource-policy lanes), **`lsp action=check`** fails closed on touched files, **`/subagent-config`** enforces hard concurrency/model/spend caps, and **[The Judge](https://getkompile.github.io/kompile/concepts/judge)** audits outcomes against observed evidence.
- **Built for any size model — from small local weights to frontier leads.** Bounded coding tools ([Local Code Index](https://getkompile.github.io/kompile/coding/code-index), [File Context](https://getkompile.github.io/kompile/coding/file-context), [LSP](https://getkompile.github.io/kompile/coding/lsp), [Diff Index](https://getkompile.github.io/kompile/coding/diff-index)), target-aware compaction, reusable [Skills](https://getkompile.github.io/kompile/concepts/skill-manager), and `/workflow` role routing let small local models (`kompile-local`), fast open-weight APIs, and frontier reasoning models run reliably under one harness.

### What Kompile is not

- **Not a single-vendor harness (Claude Code, Codex, Antigravity, etc.).** Orchestrate and inject tools into those CLIs, import and resume their transcripts, and run their models directly — without locking your workflows, memory, skills, or rules to one provider.
- **Not a "build-your-own harness" toolkit (like Pi).** Ships pre-built, opinionated safety rails out of the box, configurable via numbered interactive wizards.
- **Built to withstand sudden behavioral drift.** Deterministic guardrails, evidence-backed judging, and `/model failover` keep your repository, builds, and quotas protected when model behavior dips. Read **[Why Kompile Is Opinionated](https://getkompile.github.io/kompile/concepts/opinionated-harness)**.

---

## How Projects Work

Every repository works as a Kompile project out of the box — just run `kompile chat` or `kompile chat --web` inside any folder. Kompile scopes memory (`.kompile/memory/`), guardrails (`enforcer-config.json`, `resource-policy.json`, `hooks.json`), LSP compile databases (`lsp-check.json`), staged drafts (`.kompile/drafts.git`), `diff_index`, and process logs per project while inheriting defaults from `~/.kompile/`, and lets you work across multiple repositories concurrently in the [Web Harness](https://getkompile.github.io/kompile/concepts/web-harness). Add an optional `kompile.project.json` manifest with `kompile project init` when tracking document corpora, crawl profiles, or `kompile-app` services — see **[Projects](https://getkompile.github.io/kompile/getting-started/projects)** and **[Disk Space & GC (`/gc`)](https://getkompile.github.io/kompile/concepts/gc-and-storage)**.

---

## For Developers: Building From Source

### Prerequisites

| Requirement | Needed for | Notes |
|---|---|---|
| **Java 17** + **Maven 3.9+** | All Java / JAR builds | Required for building `kompile-cli` and `kompile-app` |
| **Node.js / npm** | Web UIs & docs | Angular chat/admin UIs (`-Dskip.ui` to skip during quick experiments) and VitePress `docs/` |
| **GraalVM JDK 21** + `patchelf` *(Linux)* | Optional AOT native binaries | Set `GRAALVM_HOME`; CLI native peaks ~6.5 GB RAM (`kompile-app-main` native requires high RAM — use `--jars-only` for fast dev builds) |
| **Eclipse DL4J (`org.eclipse.deeplearning4j:*:1.0.0-SNAPSHOT`)** | Only for `local-runtime` / `full` / ML modules | **Not required** for the slim `cli-harness` build; see [Build Your Own Dist](https://getkompile.github.io/kompile/development/build-your-own-dist) |

### 1. Fast developer workflow — Slim CLI Harness (`cli-harness`)

If you are working on the CLI harness, MCP tools, coding tools, or Web Harness UI, you do **not** need ND4J, CUDA, or GraalVM:

```bash
# Build the slim CLI harness distribution archive (portable JVM JARs)
./build-dist.sh cli-harness --jars-only

# Or compile and install directly from your local checkout into ~/.kompile (dev mode)
mvn -pl :kompile-cli-main -am -DskipTests install
bash install.sh --dev

# Build a native AOT binary for the slim CLI harness (requires GraalVM 21)
./build-dist.sh cli-harness
```

### 2. Full platform & local ML runtime builds

When building `local-runtime` or the full multi-process server stack (`kompile-server`, `kompile-chat`, `kompile-crawl-manager`, `kompile-model-staging`), pass the ND4J backend profile (`-Dkompile.backend=cpu | cuda-12.9 | zluda-rocm-7.2.4`):

```bash
# Build and install reactor modules
mvn clean install -DskipTests -Dkompile.backend=cpu

# Package a platform distribution (omit --jars-only to include GraalVM native images)
./build-dist.sh local-runtime --jars-only
./build-dist.sh cpu-intel --jars-only          # Other variants: full | hosted | cpu-arm | cuda | amd-zluda
./build-dist.sh cuda --cuda-version 12.9 --jars-only
```

See **[Development Guide](https://getkompile.github.io/kompile/development/)** and **[Build Your Own Dist](https://getkompile.github.io/kompile/development/build-your-own-dist)** for DL4J snapshot setup, backend flags, and memory sizing.

### 3. Running tests & previewing docs

```bash
# Run CLI module tests (or pass -Dtest=ClassName for targeted suites)
mvn -pl :kompile-cli-main -Dkompile.backend=cpu test

# Preview or build the VitePress docs site locally
npm --prefix docs ci
npm --prefix docs run dev      # Local preview server
npm --prefix docs run build    # Production static build
```

### Repository layout

```text
kompile/
  kompile-cli/        Slim CLI harness, TUI/Web chat, MCP server, enforcer, judge, coding tools, extensions, spins
  kompile-app/        Multi-process platform (kompile-app-main, kompile-app-chat, kompile-app-crawl-manager,
                      kompile-model-staging, RAG/crawl/graph/search modules)
  kompile-dist/       Distribution packaging, launcher scripts, and installer assemblies
  kompile-chat-local/ Offline mobile / embeddable graph-chat runtime
  docs/               VitePress documentation site (https://getkompile.github.io/kompile/)
```

---

## Documentation Map

Every section on [getkompile.github.io/kompile](https://getkompile.github.io/kompile/) starts with an entrypoint page laying out the reading order for that area:

| Step | Section Entrypoint | Start here when you want to… |
|---|---|---|
| **1** | **[Start Here (Quick Start)](https://getkompile.github.io/kompile/getting-started/)** | Install the slim `kompile` binary, run your first `kompile chat` session, learn how sessions & projects work, or compare CLI vs. Web |
| **2** | **[Quickstarts by Audience](https://getkompile.github.io/kompile/getting-started/quickstarts)** | Connect Kompile to Codex, Claude, Antigravity (`agy`), GitHub Copilot, OpenCode, OpenRouter, Fireworks, Together, or Local Models |
| **3** | **[Hands-On Walkthroughs](https://getkompile.github.io/kompile/getting-started/walkthroughs)** | Follow guided builds for remote sign-in, customizing the harness with an agent, pairing peers & remote storage, building Spins, or writing Extensions & native plugins |
| **4** | **[Harness Deep Dive](https://getkompile.github.io/kompile/concepts/harness)** | Understand surfaces (`CLI`, `Web`, `ACP`, mobile), The Enforcer, The Judge, subagents, monitors, memory, compaction, `/gc`, reasoning, skills, and cost accounting |
| **5** | **[Coding Tools](https://getkompile.github.io/kompile/coding/)** | Use bounded codebase tools: language prerequisites, fail-closed LSP verification, local code index/graph, file context, Draft Workflow, Diff Index, and test milestones |
| **6** | **[CLI, Slash Commands & Workflows](https://getkompile.github.io/kompile/cli/)** | Look up `kompile` commands, numbered wizards, `/` slash commands, multi-agent `/workflow` loops, hooks, and resource policies |
| **7** | **[MCP Tools & Configuration](https://getkompile.github.io/kompile/mcp/)** | Wire Kompile's MCP server (`mcp-stdio`, daemon, SSE) into external agents, browse the [MCP Tool Reference](https://getkompile.github.io/kompile/mcp/tools), or inspect [Configuration Reference](https://getkompile.github.io/kompile/configuration/) |
| **8** | **[Local Models, Server & Staging](https://getkompile.github.io/kompile/local-models/)** | Overlay `local-runtime`, explore compiler backends & workloads, run `kompile-model-staging`, or deploy the multi-process Kompile Server & Web UI |
| **9** | **[Platform & Knowledge Concepts](https://getkompile.github.io/kompile/concepts/)** · **[Architecture & Dev](https://getkompile.github.io/kompile/architecture/)** | Dive into crawl pipelines, hybrid RAG, `.kgraph` knowledge graphs, fact sheets, persona boundaries, or building Kompile from source |

---

## License

Released under the [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0).
