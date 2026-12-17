# Quickstarts by Audience

Pick the guide that matches the coding agents or model providers you want to wire into your federated Kompile runtime. Mix a wide variety of agents across your team's **[24/7 Software Factory](./software-factories.md)** or **[Data Wrangling & Messy Catalogs](./data-wrangling-and-logistics.md)** pipelines — every path starts from the same one-command install and gives you Kompile's managed [MCP tools](../mcp/tools.md), [Persistent Memory](../concepts/memory.md), [The Enforcer](../concepts/enforcer.md), [The Judge](../concepts/judge.md), [Subagent orchestration](../concepts/subagents.md), and [Cost & Quota Tracking](../concepts/cost-estimation.md) across both the terminal (`kompile chat`) and browser ([CLI vs. Web Harness](./cli-vs-web.md)).

## Before you start (Prerequisites)

- **OS:** macOS, Linux, or Windows (PowerShell) with `curl` (or `irm` on Windows)
- **Time:** ~3–5 minutes from install to first working session
- **Model access:** Any existing AI coding subscription or API key (Claude, ChatGPT/Codex, Gemini/Antigravity, GitHub Copilot, OpenCode, OpenRouter, Fireworks, Together) **or** offline open-weight models via `kompile install local-runtime` — no Kompile cloud account or central server required.

## Install Kompile first (all audiences)

```bash
# macOS / Linux (slim native CLI harness, prerelease channel by default)
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash
```

```powershell
# Windows PowerShell
irm https://raw.githubusercontent.com/GetKompile/kompile/main/install.ps1 | iex
```

Open a new terminal (or run `export PATH="$HOME/.kompile/bin:$PATH"` on macOS/Linux) and verify the install:

```bash
kompile --version
kompile doctor
```

**Expected output:**

```text
kompile 0.1.0-rc.3
[OK] Home: ~/.kompile
[OK] CLI harness ready (run `kompile onboard` or `kompile chat` in any project folder)
```

> [!TIP]
> **Want a safe sandbox first?** Try Kompile in a disposable folder (`mkdir kompile-sandbox && cd kompile-sandbox`) before running on a production repository. Harness configuration tools default to `dryRun=true` previews, `lsp action=rename` defaults to `dry_run=true`, and **[Drafts](../coding/draft-workflow.md)** stage edits in an isolated `.kompile/drafts.git` branch until you approve them.

See [Installation & Updates](./installation.md) for the `stable` channel, full platform installs, and air-gapped mirrors.

## Fastest way to set up any provider (interactive wizard)

You do **not** need to copy-paste long `--provider` / `--auth` / `--model` commands every time. Kompile's interactive wizards handle sign-in, live model discovery, and saving your project or global defaults once so future sessions are just `kompile chat`:

```bash
kompile onboard          # First-run wizard: detect/install harnesses, sign in, import chats, pair peers
kompile auth login       # Interactive provider sign-in wizard (or bare `/auth` inside chat)
kompile chat             # Uses saved defaults, or launches SetupWizard on first run (`kompile chat --setup` anytime)
```

Use the per-provider tables and guides below to see what Kompile adds for your vendor, pick recommended subagent tiering, or grab explicit CLI flags for scripts, CI, and one-off overrides.

---

## Coding Agents & Subscriptions

Already live in Codex, Claude Code, Antigravity, GitHub Copilot, or OpenCode? Pick your provider inside **`kompile chat --setup`** / **`kompile auth login`** (recommended) or use the direct scriptable commands below — and install any supported client CLI directly inside chat with `/install` (see **[Installable Client Harnesses](../concepts/installable-harnesses.md)**). *(Note: Gemini CLI is retired — Antigravity (`agy`) is the Gemini CLI route in Kompile.)*

| Audience | Interactive Wizard Path | Direct CLI Command (scripts / overrides) | What Kompile Adds |
|---|---|---|---|
| **[Codex](./codex.md)** | `kompile chat --setup` → OpenAI / Codex | `kompile chat --provider openai --auth oauth` or `--mode passthrough --agent codex` | Responses API + `prompt_cache_key`, live `codex app-server` model discovery, non-destructive `-c` MCP injection, enforcer/judge/subagents |
| **[Claude](./claude.md)** | `kompile chat --setup` → Anthropic / Claude | `kompile chat --provider anthropic --auth native` or `--auth api-key` | Pre-configured `PreToolUse` / `Stop` hooks, `.mcp.json` injection, Anthropic prompt-cache retention (`long`/`short`/`none`), named account switching |
| **[Antigravity (`agy`)](./antigravity.md)** | `kompile chat --setup` → Gemini / Antigravity | `kompile chat --provider gemini --auth native` or `--mode passthrough --agent agy` | Replaces retired Gemini CLI; long-lived `agy acp` transport, native tool guard redirecting file/shell/search to `mcp_kompile_*`, shared `~/.gemini/config/mcp_config.json`, compaction reload |
| **[GitHub Copilot](./github-copilot.md)** | `kompile chat --setup` → GitHub Copilot | `kompile chat --provider github-copilot --model <model>` | Multi-family Copilot routing (GPT/Codex Responses, Claude Messages, Gemini, Grok) under one subscription + live catalog discovery |
| **[OpenCode](./opencode.md)** | `kompile chat --setup` → OpenCode | `kompile chat --provider opencode` or `--mode passthrough --agent opencode` | `opencode/` Console vs `opencode-go/` subscription meters in `/usage`, `OPENCODE_CONFIG_CONTENT` Kompile-only worker tool surface |

## Inference Routers & Open-Weight APIs

Bring an API key from a router or fast open-weight host and set it up through **`kompile auth login`** + **`kompile chat --setup`** (or launch with direct flags below).

| Audience | Interactive Wizard Path | Direct CLI Command (scripts / overrides) | What Kompile Adds |
|---|---|---|---|
| **[OpenRouter](./openrouter.md)** | `kompile auth login` → OpenRouter, then `kompile chat --setup` | `kompile chat --provider openrouter --model <org/model>` | Live `/v1/models` catalog, routed prompt caching + session affinity header, live `/usage` key telemetry, single-key multi-model workflows & judges |
| **[Fireworks AI](./fireworks.md)** | `kompile auth login` → Fireworks, then `kompile chat --setup` | `kompile chat --provider fireworks --model <model>` | Live `/inference/v1/models` catalog, fast open-weight coding loops, low-latency parallel `multi_task` / `quorum_task` workers & background judges |
| **[Together AI](./together.md)** | `kompile auth login` → Together, then `kompile chat --setup` | `kompile chat --provider together --model <model>` | Live `/v1/models` catalog, cost-effective open-weight reasoning/coding models, mixed-fleet workflow teams with frontier leads |
| **[Local Models (`local-runtime`)](/local-models/)** | `kompile install local-runtime` → `kompile chat --setup` | `kompile chat --provider kompile-local` | Built-in local model inference, HuggingFace GGUF downloads, local RAG & `.kgraph` reasoning, and peer model sharing |

---

## `resolve_model` & Subagent Tiering Cheat Sheet

Every Kompile agent uses **`resolve_model`** (`action=providers|families|models`) before launching subagents (`task`, `multi_task`, `quorum_task`). `resolve_model` never runs a model turn or guesses credentials, keeps your vendor of choice whenever it hosts the requested model family (`ModelRouting`), and **automatically omits any model banned by `/subagent-config`**.

> [!WARNING]
> **Golden rule for subagents:** Never make top-tier models like **Opus** (`*opus*`) or **Fable** (`*fable*`) — or **Astra** / **Neon** — a subagent unless you are sure of the cost. Reserve frontier models for your main lead thread and pin fast, economical worker models via `/subagent-config` (saved in your Kompile home folder `~/.kompile/config/subagent-config.json` — see **[Subagents](../concepts/subagents.md)** and **[Projects](./projects.md)**; subagents never silently borrow the parent chat's Kompile-managed credential).

| Vendor / Harness | Recommended Main Agent | Recommended Subagent Worker | Recommended `/subagent-config ban` |
|---|---|---|---|
| **OpenAI / Codex** | **`gpt-6-astra`** / **`gpt-6.2-sol`** / **`gpt-5.6-sol`** | **`gpt-5.6-luna`** (always use Luna for workers) | `*astra*`, `*opus*`, `*fable*` |
| **Claude / Anthropic** | **Opus**, **Fable**, or **Sonnet** | **Sonnet** or **Haiku** | `*opus*`, `*fable*`, `*mythos*` |
| **Antigravity (`agy`) / Gemini** | **`gemini-4-neon`** (or Argon / Carbon) | **`gemini-4-hydrogen`** (or Flash; via Gemini API key or business login) | `*neon*`, `*opus*`, `*fable*`, `*astra*` |
| **GitHub Copilot** | **`gpt-5.6-sol`** or **Sonnet** | **`gpt-5.6-luna`** or **Haiku** / **Flash** | `*opus*`, `*fable*`, `*astra*`, `*neon*` |
| **OpenCode** | Preferred lead model | `opencode-go/<model>` (subscription) or fast `opencode/<model>` | `*opus*`, `*fable*`, `*astra*`, `*neon*` |
| **OpenRouter / Fireworks / Together** | Frontier lead (or fast coding model) | Dedicated low-cost open-weight workers (`deepseek`, `Qwen`, etc.) | `*opus*`, `*fable*`, `*astra*`, `*neon*` |

---

## Need companion apps (knowledge graphs, crawl manager, model staging, pipelines)?

The audience quickstarts above run purely on the slim `cli-harness` with zero server setup. Add optional companions on demand — without installing the full server:

- **[Modular Companion Apps Quickstart](./companion-modules.md)** — add **Contextual Intelligence** (`:8083` — Graph Explorer, Fact Sheets, GraphRAG QA, OWL RL entailment, extraction controls), **Crawl Manager** (`:8082`), **Model Staging** (`:8090`), **Pipeline Serving**, or **`local-runtime`** individually via `kompile install <component>`
- **[Quick Start Scenarios](/getting-started/)** — progressive walkthrough from solo coding to folder-local `.kgraph` reasoning and peer sync

## Go deeper after your first session

- [The Web Harness](../concepts/web-harness.md) — run a multi-project browser workspace (`kompile chat --web`) with live SSE controls, bounded reconnect, embedded PTY terminal, processes, sources, insights, and storage views driven directly by the CLI
- [Import & Resume: Cross-Agent Continuity](../concepts/import-and-resume.md) — import sessions from 11 external CLIs/IDEs (`claude-code`, `codex`, `agy`, `opencode`, `cursor`, `aider`, `cline`, `continue`, …), resume across vendors with target-aware compaction, and batch-recover windows with `kompile resume-all`
- [Why Kompile Is Opinionated](../concepts/opinionated-harness.md) — how the harness layers the [Enforcer](../concepts/enforcer.md), [Judge](../concepts/judge.md), [Subagents](../concepts/subagents.md), [Auditing](../concepts/auditing.md), and [Cost & Quota Estimation](../concepts/cost-estimation.md)
- [Slash Commands (`/`)](../cli/slash-commands.md) and [Interactive Workflows](../cli/workflows.md)
- [MCP Integration](/mcp/) and [MCP Tool Reference](../mcp/tools.md)
