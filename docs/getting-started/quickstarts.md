# Quickstarts by Audience

Pick the guide that matches the coding agent or inference provider you already use. Every path starts from the same zero-flag Kompile CLI install and gives you Kompile's managed tools, persistent memory, policy enforcer, judge, subagent orchestration, and cost/quota tracking.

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

Already live in Codex, Claude Code, or Antigravity? Run them inside Kompile's managed harness or wire Kompile's MCP tool server into your existing setup.

| Audience | Recommended Entry Point | Credential / Auth | What Kompile Adds |
|---|---|---|---|
| **[Codex](./codex.md)** | `kompile chat --provider openai --auth oauth` or `--mode passthrough --agent codex` | ChatGPT subscription OAuth (`kompile auth login openai --oauth`) or OpenAI API key | Responses API + `prompt_cache_key`, live `codex app-server` model discovery, non-destructive `-c` MCP injection, enforcer/judge/subagents |
| **[Claude](./claude.md)** | `kompile chat --provider anthropic --auth native` or `--auth api-key` | `claude setup-token` (`kompile auth login anthropic --oauth`) or `ANTHROPIC_API_KEY` | Pre-configured `PreToolUse` / `Stop` hooks, `.mcp.json` injection, Anthropic prompt-cache retention (`long`/`short`/`none`), named account switching |
| **[Antigravity (`agy`)](./antigravity.md)** | `kompile chat --provider gemini --auth native` or `--mode passthrough --agent agy` | Antigravity's Google login (`kompile auth login agy` via `agy acp --login`) | Long-lived `agy acp` transport, native tool guard redirecting file/shell/search to `mcp_kompile_*`, shared `~/.gemini/config/mcp_config.json`, compaction reload |

## Inference Routers & Open-Weight APIs

Bring an API key from a router or fast open-weight host and run Kompile's native agentic harness directly against its live model catalog.

| Audience | Recommended Entry Point | Credential / Auth | What Kompile Adds |
|---|---|---|---|
| **[OpenRouter](./openrouter.md)** | `kompile chat --provider openrouter --model <org/model>` | `kompile auth login openrouter` or `OPENROUTER_API_KEY` | Live `/v1/models` catalog, routed prompt caching + session affinity header, live `/usage` key telemetry, single-key multi-model workflows & judges |
| **[Fireworks AI](./fireworks.md)** | `kompile chat --provider fireworks --model <model>` | **Managed store only**: `kompile auth login fireworks` (`--stdin` / `--from-env`) | Live `/inference/v1/models` catalog, fast open-weight coding loops, low-latency parallel `multi_task` / `quorum_task` workers & background judges |
| **[Together AI](./together.md)** | `kompile chat --provider together --model <model>` | **Managed store only**: `kompile auth login together` (`--stdin` / `--from-env`) | Live `/v1/models` catalog, cost-effective open-weight reasoning/coding models, mixed-fleet workflow teams with frontier leads |

---

## Need the full platform (documents, knowledge graph, web UI)?

The audience quickstarts above run purely on the slim CLI harness with zero server setup. When you also want local embeddings, document crawling, knowledge graphs, and the browser UI, continue with the [Quick Start Scenarios](./README.md) or run `kompile install local-runtime`.

## Go deeper after your first session

- [Why Kompile Is Opinionated](../concepts/opinionated-harness.md) — how the harness layers the [Enforcer](../concepts/enforcer.md), [Judge](../concepts/judge.md), [Subagents](../concepts/subagents.md), [Auditing](../concepts/auditing.md), and [Cost & Quota Estimation](../concepts/cost-estimation.md)
- [Slash Commands (`/`)](../cli/slash-commands.md) and [Interactive Workflows](../cli/workflows.md)
- [MCP Integration](../mcp/README.md) and [MCP Tool Reference](../mcp/tools.md)
