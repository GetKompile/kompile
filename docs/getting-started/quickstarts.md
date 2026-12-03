# Quickstarts by Audience

Pick the guide that matches the coding agent or inference provider you already use. Every path starts from the same zero-flag Kompile CLI install and gives you Kompile's managed tools, persistent memory, policy enforcer, judge, subagent orchestration, and cost/quota tracking — usable in either the terminal (`kompile chat`) or the browser ([CLI vs. Web Harness](./cli-vs-web.md)).

## Install Kompile first (all audiences)

```bash
# macOS / Linux (slim native CLI harness, prerelease channel by default)
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash
```

```powershell
# Windows PowerShell
irm https://raw.githubusercontent.com/GetKompile/kompile/main/install.ps1 | iex
```

See [Installation & Updates](./installation.md) for the `stable` channel, full platform installs, and air-gapped mirrors.

---

## Coding Agents & Subscriptions

Already live in Codex, Claude Code, Antigravity, GitHub Copilot, or OpenCode? Run them inside Kompile's managed harness or wire Kompile's MCP tool server into your existing setup — or install any supported client CLI directly inside chat with `/install` (see **[Installable Client Harnesses](../concepts/installable-harnesses.md)**). *(Note: Gemini CLI is retired — Antigravity (`agy`) is the Gemini CLI route in Kompile.)*

| Audience | Recommended Entry Point | Credential / Auth | What Kompile Adds |
|---|---|---|---|
| **[Codex](./codex.md)** | `kompile chat --provider openai --auth oauth` or `--mode passthrough --agent codex` | ChatGPT subscription OAuth (`kompile auth login openai --oauth`) or OpenAI API key | Responses API + `prompt_cache_key`, live `codex app-server` model discovery, non-destructive `-c` MCP injection, enforcer/judge/subagents |
| **[Claude](./claude.md)** | `kompile chat --provider anthropic --auth native` or `--auth api-key` | `claude setup-token` (`kompile auth login anthropic --oauth`) or `ANTHROPIC_API_KEY` | Pre-configured `PreToolUse` / `Stop` hooks, `.mcp.json` injection, Anthropic prompt-cache retention (`long`/`short`/`none`), named account switching |
| **[Antigravity (`agy`)](./antigravity.md)** | `kompile chat --provider gemini --auth native` or `--mode passthrough --agent agy` | Antigravity's Google login (`kompile auth login agy` via `agy acp --login`) | Replaces retired Gemini CLI; long-lived `agy acp` transport, native tool guard redirecting file/shell/search to `mcp_kompile_*`, shared `~/.gemini/config/mcp_config.json`, compaction reload |
| **[GitHub Copilot](./github-copilot.md)** | `kompile chat --provider github-copilot --model <model>` | Device-code OAuth (`kompile auth login github-copilot`, supports `--enterprise-domain`) | Multi-family Copilot routing (GPT/Codex Responses, Claude Messages, Gemini, Grok) under one subscription + live catalog discovery |
| **[OpenCode](./opencode.md)** | `kompile chat --provider opencode` or `--mode passthrough --agent opencode` | Native `opencode auth` (`kompile auth login opencode`) or Kompile-managed OpenCode API key | `opencode/` Console vs `opencode-go/` subscription meters in `/usage`, `OPENCODE_CONFIG_CONTENT` Kompile-only worker tool surface |

## Inference Routers & Open-Weight APIs

Bring an API key from a router or fast open-weight host and run Kompile's native agentic harness directly against its live model catalog.

| Audience | Recommended Entry Point | Credential / Auth | What Kompile Adds |
|---|---|---|---|
| **[OpenRouter](./openrouter.md)** | `kompile chat --provider openrouter --model <org/model>` | `kompile auth login openrouter` or `OPENROUTER_API_KEY` | Live `/v1/models` catalog, routed prompt caching + session affinity header, live `/usage` key telemetry, single-key multi-model workflows & judges |
| **[Fireworks AI](./fireworks.md)** | `kompile chat --provider fireworks --model <model>` | **Managed store only**: `kompile auth login fireworks` (`--stdin` / `--from-env`) | Live `/inference/v1/models` catalog, fast open-weight coding loops, low-latency parallel `multi_task` / `quorum_task` workers & background judges |
| **[Together AI](./together.md)** | `kompile chat --provider together --model <model>` | **Managed store only**: `kompile auth login together` (`--stdin` / `--from-env`) | Live `/v1/models` catalog, cost-effective open-weight reasoning/coding models, mixed-fleet workflow teams with frontier leads |
| **[Local Models (`local-runtime`)](../local-models/README.md)** | `kompile install local-runtime` → `kompile chat --provider kompile-local` | None (`auth=none`, optional `HF_TOKEN` for gated HuggingFace repos) | First-party ND4J/DL4J CPU/GPU inference, HuggingFace GGUF downloads, lease-pooled VRAM safety, dense RAG/graph reasoning, and `kompile-peer` GPU sharing |

---

## `resolve_model` & Subagent Tiering Cheat Sheet

Every Kompile agent uses **`resolve_model`** (`action=providers|families|models`) before launching subagents (`task`, `multi_task`, `quorum_task`). `resolve_model` never runs a model turn or guesses credentials, keeps your vendor of choice whenever it hosts the requested model family (`ModelRouting`), and **automatically omits any model banned by `/subagent-config`**.

> [!WARNING]
> **Golden rule for subagents:** Never make top-tier models like **Opus** (`*opus*`) or **Fable** (`*fable*`) — or **Astra** / **Neon** — a subagent unless you are sure of the cost. Reserve frontier models for your main lead thread and pin fast, economical worker models in `~/.kompile/config/subagent-config.json` (remembering that subagents never silently borrow the parent chat's Kompile-managed credential).

| Vendor / Harness | Recommended Main Agent | Recommended Subagent Worker | Recommended `/subagent-config ban` |
|---|---|---|---|
| **OpenAI / Codex** | **`gpt-6-astra`** / **`gpt-6.2-sol`** / **`gpt-5.6-sol`** | **`gpt-5.6-luna`** (always use Luna for workers) | `*astra*`, `*opus*`, `*fable*` |
| **Claude / Anthropic** | **Opus**, **Fable**, or **Sonnet** | **Sonnet** or **Haiku** | `*opus*`, `*fable*`, `*mythos*` |
| **Antigravity (`agy`) / Gemini** | **`gemini-4-neon`** (or Argon / Carbon) | **`gemini-4-hydrogen`** (or Flash; via Gemini API key or business login) | `*neon*`, `*opus*`, `*fable*`, `*astra*` |
| **GitHub Copilot** | **`gpt-5.6-sol`** or **Sonnet** | **`gpt-5.6-luna`** or **Haiku** / **Flash** | `*opus*`, `*fable*`, `*astra*`, `*neon*` |
| **OpenCode** | Preferred lead model | `opencode-go/<model>` (subscription) or fast `opencode/<model>` | `*opus*`, `*fable*`, `*astra*`, `*neon*` |
| **OpenRouter / Fireworks / Together** | Frontier lead (or fast coding model) | Dedicated low-cost open-weight workers (`deepseek`, `Qwen`, etc.) | `*opus*`, `*fable*`, `*astra*`, `*neon*` |

---

## Need the full platform (documents, knowledge graph, web UI)?

The audience quickstarts above run purely on the slim CLI harness with zero server setup. When you also want local embeddings, document crawling, knowledge graphs, and the browser UI, continue with the [Quick Start Scenarios](./README.md) or run `kompile install local-runtime`.

## Go deeper after your first session

- [The Web Harness](../concepts/web-harness.md) — run a multi-project browser workspace (`kompile chat --web`) with live SSE controls, bounded reconnect, embedded PTY terminal, processes, sources, insights, and storage views driven directly by the CLI
- [Import & Resume: Cross-Agent Continuity](../concepts/import-and-resume.md) — import sessions from 11 external CLIs/IDEs (`claude-code`, `codex`, `agy`, `opencode`, `cursor`, `aider`, `cline`, `continue`, …), resume across vendors with target-aware compaction, and batch-recover windows with `kompile resume-all`
- [Why Kompile Is Opinionated](../concepts/opinionated-harness.md) — how the harness layers the [Enforcer](../concepts/enforcer.md), [Judge](../concepts/judge.md), [Subagents](../concepts/subagents.md), [Auditing](../concepts/auditing.md), and [Cost & Quota Estimation](../concepts/cost-estimation.md)
- [Slash Commands (`/`)](../cli/slash-commands.md) and [Interactive Workflows](../cli/workflows.md)
- [MCP Integration](../mcp/README.md) and [MCP Tool Reference](../mcp/tools.md)
