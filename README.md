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
  <strong>The Peer-Synced Workbench for Coding Agents</strong><br />
  Unify Claude Code, Codex, OpenCode, and Hermes with local search, peer-synced recall, and mechanical guardrails. Replaces single-box scratchpads and cloud memory SaaS.
</p>

<p align="center">
  <a href="https://github.com/GetKompile/kompile/actions/workflows/release.yml"><img src="https://github.com/GetKompile/kompile/actions/workflows/release.yml/badge.svg" alt="Release" /></a>
  <a href="https://github.com/GetKompile/kompile/actions/workflows/pages.yml"><img src="https://github.com/GetKompile/kompile/actions/workflows/pages.yml/badge.svg" alt="Docs" /></a>
  <a href="https://github.com/GetKompile/kompile/actions/workflows/release-contracts.yml"><img src="https://github.com/GetKompile/kompile/actions/workflows/release-contracts.yml/badge.svg" alt="Release Contracts" /></a>
  <a href="https://github.com/GetKompile/kompile/releases"><img src="https://img.shields.io/github/v/release/GetKompile/kompile?include_prereleases&label=release" alt="Latest Release" /></a>
  <a href="https://github.com/GetKompile/kompile/pkgs/container/kompile"><img src="https://img.shields.io/badge/ghcr.io-getkompile%2Fkompile-2563EB?logo=docker&logoColor=white" alt="GHCR Container Image" /></a>
  <a href="https://discord.gg/wjbxqVZFdF"><img src="https://img.shields.io/badge/Discord-Join%20Kompile-5865F2?logo=discord&logoColor=white" alt="Join Kompile Discord" /></a>
  <a href="https://www.apache.org/licenses/LICENSE-2.0"><img src="https://img.shields.io/badge/license-Apache%202.0-blue.svg" alt="Apache-2.0 License" /></a>
</p>

<p align="center">
  <a href="https://docs.getkompile.com/"><strong>Get Started (Docs)</strong></a> ·
  <a href="https://discord.gg/wjbxqVZFdF"><strong>Discord</strong></a> ·
  <a href="https://docs.getkompile.com/concepts/memory-layer-for-other-harnesses">Peer-Synced Recall &amp; Search</a> ·
  <a href="https://getkompile.github.io/kompile/krucible/">Krucible (Decision Support)</a> ·
  <a href="https://getkompile.github.io/kompile/getting-started/data-wrangling-and-logistics">Messy Data &amp; Catalogs</a> ·
  <a href="https://getkompile.github.io/kompile/getting-started/software-factories">24/7 Software Factories</a> ·
  <a href="https://getkompile.github.io/kompile/getting-started/quickstarts">Quickstarts</a> ·
  <a href="https://getkompile.github.io/kompile/concepts/why-kompile">Why Kompile</a> ·
  <a href="https://getkompile.github.io/kompile/concepts/custom-harness-integration">Custom Harness Vendors</a> ·
  <a href="https://getkompile.github.io/kompile/SKILL.md">Agent Skill (<code>SKILL.md</code>)</a> ·
  <a href="https://github.com/GetKompile/kompile/releases">Releases</a>
</p>

---

## The Four Problems Kompile Fixes

- **Runaway token bills & rate limits:** Bounded tools keep raw log dumps out of context, subagent policies cap expensive frontier models on routine worker tasks, model failover routes around throttles, and weekly usage alarms catch spend spikes early.
- **Vendor lock-in & fragmented memory:** Keep using Claude Code, Codex, OpenCode, Hermes, or Antigravity. Plug Kompile in over MCP or open their sessions in the browser workspace so every agent shares one plain-file `.kompile/` folder synced across your machines over pinned TLS.
- **Smaller & local models breaking down without structure:** Multi-step code navigation (`local_code_index`, `code_graph`, `file_context`), mechanical pre-tool rules (Enforcer), file edit locks, staged Drafts, fail-closed LSP verification, and evidence-backed Judge checks keep cheaper and open-weight models reliable.
- **No clean review surface for multi-agent code changes:** Add the dedicated **Coding Tools** app (`:8084`, `kompile install coding-tools`) to inspect agent-attributed diffs (`diff_index`), staged Drafts, Code Index lookups, build provenance, and Test Milestones before anything touches your working tree.

*(Need decision support agents over messy catalogs, PDFs, invoices, and ERPs? See **[Krucible](https://getkompile.github.io/kompile/krucible/)** — our dedicated Contextual Intelligence `:8083` harness built on the same foundation. Not an IT/SecOps MCP proxy like Obot, Mintive, or ToolHive; Kompile runs cleanly behind any enterprise gateway. See [Why Kompile](https://getkompile.github.io/kompile/concepts/why-kompile).)*

---

## For End Users: Install & Use

Kompile installs in one command with both the terminal CLI and browser Web Harness ready to use.

### 1. Install

**macOS & Linux**
```bash
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash
```

**Windows (PowerShell)**
```powershell
irm https://raw.githubusercontent.com/GetKompile/kompile/main/install.ps1 | iex
```

**Docker & Docker Compose (GHCR — `linux/amd64` & `linux/arm64`)**
```bash
docker pull ghcr.io/getkompile/kompile:latest
docker run --rm -it -p 8081:8081 -v "$(pwd)":/workspace -v kompile-home:/home/kompile/.kompile \
  ghcr.io/getkompile/kompile:latest chat --web --web-port 8081
```

*Need GPU passthrough (**NVIDIA CUDA**, **AMD ROCm/ZLUDA**, **Vulkan**), hardware-optimized presets (**NVIDIA DGX Spark GB10**, **AMD Strix Halo `gfx1151`**, **RTX 5090/4090**), **multi-peer federated Compose**, **all Kompile sub-applications** (`:8081`–`:8084`, `:8090`, `:8080`), or **Mobile Phone Harnesses** (Android Vulkan/Tensor G3 APKs, iOS Metal archive, and embeddable AOT libraries)?* See **[Docker, GPU Compose & Mobile Harnesses](https://docs.getkompile.com/getting-started/docker)**, [`deploy/docker-compose/`](deploy/docker-compose/), and **[Embeddable AOT Mobile Harness](https://docs.getkompile.com/concepts/mobile-embeddable-harness)**.

*Prefer not to run a remote install script?* Follow the **[Step-by-Step Manual Install (No Script)](https://getkompile.github.io/kompile/getting-started/manual-install)** to download a release archive, verify its SHA-256 checksum, and install by hand.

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
- **Modular companion apps (optional overlays):** `kompile install coding-tools` (`:8084` PR/diff & code review UI), `kompile install contextual-intelligence` (`:8083` Graph Explorer, Fact Sheets, GraphRAG QA, OWL RL), `kompile install crawl-manager` (`:8082`), `kompile install model-staging` (`:8090`), `kompile install pipeline-serving` — see [Modular Companion Apps](https://getkompile.github.io/kompile/getting-started/companion-modules)
- **Self-hosted local models (optional add-on):** `kompile install local-runtime` — auto-configured for your machine; see [Local Models](https://getkompile.github.io/kompile/local-models/)
- **Full multi-process platform (optional):** `curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash -s -- --variant full`

### 4. Stay updated

```bash
kompile list                      # Show installed distribution and companion overlays
kompile update                    # Self-update core + installed companions with SHA-256 verification
kompile update channel stable     # Pin to stable releases (default tracks prerelease candidates)
kompile doctor                    # Verify installation, PATH, and configured backends
```

> **Using an external AI coding agent?** Point it at Kompile's public **[Agent Skill (`SKILL.md`)](https://getkompile.github.io/kompile/SKILL.md)** (`https://getkompile.github.io/kompile/SKILL.md`) so it knows how to operate inside and configure the harness automatically.

---

## Key Capabilities

| Feature | What you get | Guide |
|---|---|---|
| **Federated Across Systems & Vendors** | Pair laptops, build machines, GPU workstations, team storage, external agent CLIs, and workspace data connectors over encrypted peers (`kompile peer`) and unified sources (`/sources`) | [Peers & Sources](https://getkompile.github.io/kompile/concepts/peers-and-sources) |
| **24/7 Software Factories** | Orchestrate a wide variety of agents across providers to serve a team continuously — with live monitors, auto-compaction, model failover, shared skills/memories, and multi-project browser supervision | [24/7 Software Factories](https://getkompile.github.io/kompile/getting-started/software-factories) |
| **Built-In Code Control & Review (`:8084`)** | Give smaller and local models multi-step code navigation ([Code Index & Code Graph](https://getkompile.github.io/kompile/coding/code-index)), enforce rules before tools run ([The Enforcer](https://getkompile.github.io/kompile/concepts/enforcer)), lock concurrent file edits, stage reviewable [Drafts](https://getkompile.github.io/kompile/coding/draft-workflow), audit per-agent diffs ([Diff Index](https://getkompile.github.io/kompile/coding/diff-index)), verify with fail-closed [LSP](https://getkompile.github.io/kompile/coding/lsp), and review everything in the dedicated **Coding Tools** browser UI (`:8084`) | [Coding Tools](https://getkompile.github.io/kompile/coding/) |
| **Krucible (Decision Support Over Messy Data)** | Dedicated Contextual Intelligence (`:8083`) harness built on Kompile for reconciling catalogs, spreadsheets, PDFs, and ERP exports into portable `.kgraph` models with fuzzy ontologies and walkable [Reasoning Traces](https://getkompile.github.io/kompile/concepts/reasoning-traces) | [Explore Krucible](https://getkompile.github.io/kompile/krucible/) |
| **MCP Tooling & Agent Passthrough** | Inject Kompile's code control, memory, search, and graph-reasoning tools directly into Claude Code, Codex, Antigravity (`agy`), Copilot, OpenCode, or Kompile's own agentic chat over MCP | [Connect your agents](https://getkompile.github.io/kompile/mcp/) |
| **Modular Companions & Any Model** | Start with the core CLI & Web Harness (`:8081`), mix cloud APIs, subscriptions, or optional local models (`local-runtime`), and add `coding-tools` (`:8084`), `contextual-intelligence` (`:8083`), `crawl-manager` (`:8082`), `model-staging` (`:8090`), or `pipeline-serving` only when needed | [Modular companions quickstart](https://getkompile.github.io/kompile/getting-started/companion-modules) |

---

## Modular Ways to Run Kompile

| Surface | What it gives you | Start with |
|---|---|---|
| **CLI & Web Harness (`cli-harness`)** | Interactive terminal & multi-project Web Harness (`:8081` — bidirectional 3rd-party sessions, `/logs` with remote peer logs, inline failed-turn diagnostics, `/integrations`, `/channels`, `/sources`, `/insights`, `/storage`, embedded PTY terminal), MCP stdio tools, agent passthrough, LSP/code-index, and self-updates | `install.sh` / `install.ps1` *(default)* |
| **Standalone Companions** | Add individual apps onto `cli-harness`: **Coding Tools** (`:8084` PR/diff & code review UI), **Contextual Intelligence** (`:8083` Graph Explorer, Fact Sheets, GraphRAG QA, OWL RL, extraction controls), **Crawl Manager** (`:8082`), **Model Staging** (`:8090`), or **Pipeline Serving** — auto-detected by CLI, MCP, and Web Chat (with one-click **Start** pills) | `kompile install <component>` ([Quickstart](https://getkompile.github.io/kompile/getting-started/companion-modules)) |
| **Local Runtime (`local-runtime`)** | Optional add-on for folder-local embeddings, dense search, OCR/VLMs, `.kgraph` reasoning, and local open-weight models — auto-configured for your machine | `kompile install local-runtime` |
| **Full Platform (`full`)** | Optional multi-process server stack (`kompile-server :8080`, `kompile-chat :8081`, `kompile-crawl-manager :8082`, `kompile-contextual-intelligence :8083`, `kompile-model-staging :8090`) for shared team deployments | `install.sh --variant full` |

---

## What the Kompile Runtime Assumes

Kompile is built around three practical assumptions about running federated AI agents on real codebases and messy enterprise data:

- **Agents run 24/7 across systems — always with live supervision.** Long autonomous loops, background builds, cross-machine [Peers & Sources](https://getkompile.github.io/kompile/concepts/peers-and-sources), and parallel subagents are first-class (`process` wake-up monitors, `/auto-compact`, `/model failover`, `kompile resume-all`, and bounded SSE reconnect in the [Web Harness](https://getkompile.github.io/kompile/concepts/web-harness)), paired with continuous visibility (`/usage`, `/cost`, `/subagent-breakdown`, `/test-milestones`, mandatory subagent `progress` reports, and [Auditing & Provenance](https://getkompile.github.io/kompile/concepts/auditing)).
- **Assume agents will violate rules or guess on messy data — verify mechanically.** Prompts are guidance, not a boundary. For software factories, **[The Enforcer](https://getkompile.github.io/kompile/concepts/enforcer)** blocks violations mechanically before execution (read-before-edit, dedicated file/search/build tools, [Draft Workflow](https://getkompile.github.io/kompile/coding/draft-workflow), `edit_coordinator` locks, resource-policy lanes), **`lsp action=check`** fails closed on touched files, **`/subagent-config`** enforces hard concurrency/model/spend caps, and **[The Judge](https://getkompile.github.io/kompile/concepts/judge)** audits outcomes against observed evidence. For messy, high-volume data (e-commerce catalogs, logistics, procurement, and similar item-heavy datasets), **[Graphs & Grounded Reasoning](https://getkompile.github.io/kompile/concepts/graphs-and-reasoning)** and **[Reasoning Traces](https://getkompile.github.io/kompile/concepts/reasoning-traces)** require claims to show their references, confidence, and evidence gaps.
- **Built for a wide variety of models — from small local weights to frontier leads.** Bounded coding tools ([Local Code Index](https://getkompile.github.io/kompile/coding/code-index), [File Context](https://getkompile.github.io/kompile/coding/file-context), [LSP](https://getkompile.github.io/kompile/coding/lsp), [Diff Index](https://getkompile.github.io/kompile/coding/diff-index)), structured type and reasoning tools, target-aware compaction, reusable [Skills](https://getkompile.github.io/kompile/concepts/skill-manager), and `/workflow` role routing let small local models (`kompile-local`), fast open-weight APIs, and frontier reasoning models collaborate reliably under one runtime.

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
