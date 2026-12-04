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
  Native CLI &amp; Web agent harness, fail-closed coding tools, local knowledge graphs, hybrid RAG, and self-hosted model serving — running on your own hardware.
</p>

<p align="center">
  <a href="https://github.com/GetKompile/kompile/actions/workflows/release.yml"><img src="https://github.com/GetKompile/kompile/actions/workflows/release.yml/badge.svg" alt="Release" /></a>
  <a href="https://github.com/GetKompile/kompile/actions/workflows/pages.yml"><img src="https://github.com/GetKompile/kompile/actions/workflows/pages.yml/badge.svg" alt="Docs" /></a>
  <a href="https://github.com/GetKompile/kompile/actions/workflows/release-contracts.yml"><img src="https://github.com/GetKompile/kompile/actions/workflows/release-contracts.yml/badge.svg" alt="Release Contracts" /></a>
  <a href="https://github.com/GetKompile/kompile/releases"><img src="https://img.shields.io/github/v/release/GetKompile/kompile?include_prereleases&label=release" alt="Latest Release" /></a>
  <a href="https://www.apache.org/licenses/LICENSE-2.0"><img src="https://img.shields.io/badge/license-Apache%202.0-blue.svg" alt="Apache-2.0 License" /></a>
</p>

<p align="center">
  <a href="https://getkompile.github.io/kompile/"><strong>Documentation</strong></a> ·
  <a href="https://getkompile.github.io/kompile/getting-started/">Start Here</a> ·
  <a href="https://getkompile.github.io/kompile/getting-started/quickstarts">Quickstarts</a> ·
  <a href="https://getkompile.github.io/kompile/getting-started/walkthroughs">Walkthroughs</a> ·
  <a href="https://getkompile.github.io/kompile/concepts/harness">Harness Deep Dive</a> ·
  <a href="https://getkompile.github.io/kompile/SKILL.md">Agent Skill (<code>SKILL.md</code>)</a> ·
  <a href="https://github.com/GetKompile/kompile/releases">Releases</a>
</p>

---

## Install in 30 seconds

Kompile installs by default as a slim, backend-agnostic **`cli-harness`** — **no Java runtime, GPU drivers, or hardware classifiers required**.

**macOS & Linux**
```bash
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash
```

**Windows (PowerShell)**
```powershell
irm https://raw.githubusercontent.com/GetKompile/kompile/main/install.ps1 | iex
```

**Start your first session**
```bash
kompile onboard          # Interactive wizard: harnesses, auth, chat import, peers
kompile chat             # Terminal coding harness (or `kompile chat --web` for the browser UI)
```

> Release channels track `prerelease` candidates by default with SHA-256 verification and self-update (`kompile update`). Pin to stable releases anytime with `kompile update channel stable`. See **[Installation & Updates](https://getkompile.github.io/kompile/getting-started/installation)** for air-gapped mirrors and full platform variants.

---

## What the Kompile harness assumes

Kompile is built around three practical assumptions about running AI agents on real codebases — and every tool, guardrail, and config surface reflects them:

- **Agents can run 24/7 — always with live monitoring.** Long autonomous loops, background builds, and parallel subagents are first-class (`process` wake-up monitors, `/auto-compact`, `/model failover`, `kompile resume-all`, and bounded SSE reconnect in the [Web Harness](https://getkompile.github.io/kompile/concepts/web-harness)), paired with continuous visibility (`/usage`, `/cost`, `/subagent-breakdown`, `/test-milestones`, mandatory subagent `progress` reports, and [Auditing & Provenance](https://getkompile.github.io/kompile/concepts/auditing)).
- **Assume agents will violate rules — enforce mechanically, don't rely on prompts.** Prompts are guidance, not a boundary. **[The Enforcer](https://getkompile.github.io/kompile/concepts/enforcer)** blocks violations before execution (read-before-edit, dedicated file/search/build tools, [Draft Workflow](https://getkompile.github.io/kompile/coding/draft-workflow), `edit_coordinator` locks, resource-policy lanes), **`lsp action=check`** fails closed on touched files, **`/subagent-config`** enforces hard concurrency/model/spend caps, and **[The Judge](https://getkompile.github.io/kompile/concepts/judge)** audits outcomes against observed evidence.
- **Built for any size model — from small local weights to frontier leads.** Bounded coding tools ([Local Code Index](https://getkompile.github.io/kompile/coding/code-index), [File Context](https://getkompile.github.io/kompile/coding/file-context), [LSP](https://getkompile.github.io/kompile/coding/lsp)), target-aware compaction, reusable [Skills](https://getkompile.github.io/kompile/concepts/skill-manager), and `/workflow` role routing let small local models (`kompile-local`), open-weight APIs, and frontier reasoning models run reliably under one harness.

### What Kompile is not

- **Not a single-vendor harness.** Orchestrate and inject tools into Claude Code, Codex, Antigravity (`agy`), GitHub Copilot, and OpenCode — or import and resume transcripts across 11 external CLIs/IDEs — without locking your memory, rules, or workflows to one vendor.
- **Not a blank-canvas DIY toolkit.** Safety rails ship pre-built and configurable via numbered interactive wizards (`/enforcer`, `/judge`, `/subagent-config`, `/hooks`, `/resources`, `/workflow`).
- **Built to withstand sudden behavioral drift.** Whether drift comes from silent provider quantization, compaction loss, or reckless shell commands, deterministic guardrails and automatic failover keep your repository and quotas protected. Read **[Why Kompile Is Opinionated](https://getkompile.github.io/kompile/concepts/opinionated-harness)**.

---

## Core capabilities

| Pillar | What you get | Learn more |
|---|---|---|
| **Native CLI, Web & Editor Harness** | Self-contained native binary + portable JVM fallback, TUI (`kompile chat`), multi-project browser UI (`kompile chat --web`), ACP v1 editor server (`kompile acp`), and embeddable mobile C ABI | [Harness Deep Dive](https://getkompile.github.io/kompile/concepts/harness) |
| **Bounded Coding Tools** | Language-server intelligence & fail-closed `lsp action=check`, ANTLR4 local code index & code graph, file context/notes, `draft` staging workflow, and automatic test milestones | [Coding Tools](https://getkompile.github.io/kompile/coding/) |
| **MCP Tooling & Passthrough** | Expose Kompile tools over `mcp-stdio`, shared Unix-socket daemon (`kompile serve`), or HTTP/SSE with `--profile` / `--schema-level` compaction and progressive `activate_tools` | [MCP Integration](https://getkompile.github.io/kompile/mcp/) |
| **Knowledge Graphs & Grounded Reasoning** | Crawl PDFs, codebases, Slack, Confluence, Jira, Drive, and Office docs into portable `.kgraph` graphs with OWL-RL/fuzzy types, Datalog, PSL, MEBN, KGE, and verifiable derivation trails | [Graphs & Reasoning](https://getkompile.github.io/kompile/concepts/graphs-and-reasoning) |
| **Extensions, Spins & Peer Sync** | Built-in extensions, declarative JSON & process packages, drop-in SPI JARs (`kompile extension install`), GraalVM native plugins, shareable `kompile spin` personas, and pinned-TLS `kompile peer` sync | [Walkthroughs](https://getkompile.github.io/kompile/getting-started/walkthroughs) |
| **Optional Self-Hosted Local Models** | Overlay `local-runtime` to run Eclipse DL4J / ND4J embeddings, OCR/VLMs, and LLMs on CPU, Apple Silicon (`mps`), NVIDIA (`cuda-12.9`), AMD (`zluda`), or `vulkan` — or share GPUs over `kompile-peer` | [Local Models](https://getkompile.github.io/kompile/local-models/) |

---

## Three ways to run Kompile

| Surface | What it gives you | Start with |
|---|---|---|
| **Slim CLI Harness (`cli-harness`)** | Native `kompile` binary, terminal & web chat, MCP stdio tools, agent passthrough, LSP/code-index, and self-updates — **no Java or GPU drivers required** | `install.sh` / `install.ps1` *(default)* |
| **Local ML Runtime (`local-runtime`)** | Optional overlay adding local dense embeddings, hybrid RAG, OCR/VLM pipelines, graph reasoning, and `kompile-local` model serving on your CPU/GPU | `kompile install local-runtime` |
| **Full Platform (`full` / GPU variants)** | Optional multi-process server stack (`kompile-server` `:8080`, `kompile-chat` `:8081`, `kompile-crawl-manager` `:8082`, `kompile-model-staging` `:8090`) with bundled runtime | `install.sh --variant full` |

> **Do you need hardware classifiers (`cuda`, `zluda`, `avx2`, `mps`, `vulkan`)?** Not if you are using Kompile as a coding harness with cloud APIs, subscriptions, passthrough CLIs, or external local endpoints (Ollama/vLLM/LM Studio). Hardware classifiers only apply when opting into `local-runtime` or `full` to run local DL4J/ND4J compute directly on your machine — and `kompile install local-runtime` auto-detects the right backend.

---

## How projects work

Any repository works as a Kompile project immediately — just `cd` in and run `kompile chat` or `kompile chat --web`. Kompile layers **project-scoped overrides** under `<project>/.kompile/` (`chat-config.json`, `enforcer-config.json`, `resource-policy.json`, `hooks.json`, `lsp-check.json`, `memory/`, `drafts.git`, and `process-output/`) on top of global `~/.kompile/` defaults, manages `AGENTS.md` / `.mcp.json` via `project_config`, and lets you run up to 8 concurrent chats across multiple repositories in the [Web Harness](https://getkompile.github.io/kompile/concepts/web-harness).

When a repository also tracks document corpora, crawl profiles, fact sheets, or `kompile-app` services, run `kompile project init` to add a `kompile.project.json` manifest. See **[Projects](https://getkompile.github.io/kompile/getting-started/projects)** and **[Disk Space & GC (`/gc`)](https://getkompile.github.io/kompile/concepts/gc-and-storage)**.

---

## Quickstarts by audience

Pick the guide for the coding agent or model provider you already use — full table in **[Quickstarts by Audience](https://getkompile.github.io/kompile/getting-started/quickstarts)**:

- **Coding agents & subscriptions:** [Codex](https://getkompile.github.io/kompile/getting-started/codex) · [Claude](https://getkompile.github.io/kompile/getting-started/claude) · [Antigravity (`agy`)](https://getkompile.github.io/kompile/getting-started/antigravity) · [GitHub Copilot](https://getkompile.github.io/kompile/getting-started/github-copilot) · [OpenCode](https://getkompile.github.io/kompile/getting-started/opencode)
- **Inference routers & open-weight APIs:** [OpenRouter](https://getkompile.github.io/kompile/getting-started/openrouter) · [Fireworks AI](https://getkompile.github.io/kompile/getting-started/fireworks) · [Together AI](https://getkompile.github.io/kompile/getting-started/together)
- **Self-hosted hardware:** [Local Models (`local-runtime`)](https://getkompile.github.io/kompile/local-models/)

> **Using an external AI coding agent?** Point it at Kompile's public **[Agent Skill (`SKILL.md`)](https://getkompile.github.io/kompile/SKILL.md)** so it knows how to operate inside and configure the harness automatically.

---

## Documentation map

Every section on [getkompile.github.io/kompile](https://getkompile.github.io/kompile/) begins with an entrypoint page laying out the reading order for that area:

| Step | Section Entrypoint | Start here when you want to… |
|---|---|---|
| **1** | **[Start Here (Quick Start)](https://getkompile.github.io/kompile/getting-started/)** | Install the slim `kompile` binary, run your first `kompile chat` session, learn how sessions & projects work, or compare CLI vs. Web |
| **2** | **[Quickstarts by Audience](https://getkompile.github.io/kompile/getting-started/quickstarts)** | Connect Kompile to Codex, Claude, Antigravity (`agy`), GitHub Copilot, OpenCode, OpenRouter, Fireworks, Together, or Local Models |
| **3** | **[Hands-On Walkthroughs](https://getkompile.github.io/kompile/getting-started/walkthroughs)** | Follow guided builds for remote sign-in, customizing guardrails with an agent, pairing peers & remote storage, building Spins, or writing Extensions & native plugins |
| **4** | **[Harness Deep Dive](https://getkompile.github.io/kompile/concepts/harness)** | Understand surfaces (`CLI`, `Web`, `ACP`, mobile), The Enforcer, The Judge, subagents, monitors, memory, reasoning, skills, and cost/quota accounting |
| **5** | **[Coding Tools](https://getkompile.github.io/kompile/coding/)** | Use bounded codebase tools: language prerequisites, fail-closed LSP verification, local code index/graph, file context, Draft Workflow, and test milestones |
| **6** | **[CLI, Slash Commands & Workflows](https://getkompile.github.io/kompile/cli/)** | Look up `kompile` commands, numbered wizards, `/` slash commands, multi-agent `/workflow` loops, hooks, and resource policies |
| **7** | **[MCP Tools & Configuration](https://getkompile.github.io/kompile/mcp/)** | Wire Kompile's MCP server (`mcp-stdio`, daemon, SSE) into external agents, browse the [MCP Tool Reference](https://getkompile.github.io/kompile/mcp/tools), or inspect [Configuration Reference](https://getkompile.github.io/kompile/configuration/) |
| **8** | **[Local Models, Server & Staging](https://getkompile.github.io/kompile/local-models/)** | Overlay `local-runtime`, explore compiler backends & workloads, run `kompile-model-staging`, or deploy the multi-process Kompile Server & Web UI |
| **9** | **[Platform Concepts](https://getkompile.github.io/kompile/concepts/)** · **[Architecture & Dev](https://getkompile.github.io/kompile/architecture/)** | Dive into crawl pipelines, hybrid RAG, `.kgraph` knowledge graphs, fact sheets, persona boundaries, or building Kompile from source |

---

## Building from source

Requires **Java 17** and **Maven 3.9+** (**GraalVM 21** for native-image builds). See **[Development Guide](https://getkompile.github.io/kompile/development/)** and **[Build Your Own Dist](https://getkompile.github.io/kompile/development/build-your-own-dist)** for backend flags, local DL4J snapshot setup, and memory requirements.

```bash
# Build and install reactor modules
mvn clean install -DskipTests

# Build a canonical platform distribution (cli-only | hosted | cpu-intel | cpu-arm | cuda | amd-zluda)
./build-dist.sh cli-only --jars-only
```

### Repository layout

```
kompile/
  kompile-cli/        CLI harness, TUI/Web chat, MCP server, enforcer, judge, extensions, spins
  kompile-app/        Multi-process platform (kompile-app-main, kompile-app-chat,
                      kompile-app-crawl-manager, kompile-model-staging, RAG/crawl/graph/search modules)
  kompile-dist/       Distribution packaging, launcher scripts, and installer assemblies
  docs/               VitePress documentation site (https://getkompile.github.io/kompile/)
```

---

## License

Released under the [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0).
