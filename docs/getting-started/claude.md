# Quickstart for Claude Users

Whether you use a **Claude Code subscription** or an **Anthropic API key**, Kompile integrates cleanly with Claude in three modes: Kompile's native Claude Code route, direct Anthropic API chat, or standalone Claude Code wired to Kompile's MCP server.

## Choose your path

| Path | Best when you want… | Command |
|---|---|---|
| **1. Anthropic Native / Claude Code route** | Your Claude subscription (`claude setup-token` or ambient `claude /login`) with Kompile UI, hooks, MCP tools, skills, and transcripts | `kompile chat --provider anthropic --auth native` |
| **2. Anthropic Direct API** | Direct API billing with Kompile's own tool loop, explicit Anthropic prompt caching, subagents, enforcer, and exact `/cost` | `kompile chat --provider anthropic --auth api-key` |
| **3. Passthrough or Standalone Claude Code** | Claude Code's native terminal or standalone `claude` calling Kompile's MCP tools | `kompile passthrough --agent claude` or `.mcp.json` |

---

## Path 1: Claude Subscription (Native Claude Code Route)

Kompile supports two subscription credential styles:

1. **Managed setup tokens (recommended for multiple accounts)**: `kompile auth login anthropic --oauth` runs `claude setup-token` and stores the token under Kompile's `claude-code` credential store. Kompile injects it as `CLAUDE_CODE_OAUTH_TOKEN` whenever it launches `claude` — never overwriting your ambient `claude /login` state.
2. **Ambient Claude Code login**: If you already ran `claude /login`, Kompile can use that login directly.

### 1. Authenticate

```bash
# Capture a managed Claude Code setup token (opens browser approval)
kompile auth login anthropic --oauth

# Optional: store a separate work account without switching the global default
kompile auth login anthropic --oauth --name work --no-switch
kompile auth list claude-code
```

> Manage or revoke active setup tokens at **claude.ai → Settings → Claude Code**.

### 2. Start chatting

```bash
cd /path/to/your/repo

# Native Claude Code route inside Kompile Standard Chat
kompile chat --provider anthropic --auth native

# Override model or effort (supports Claude aliases like sonnet, opus, haiku)
kompile chat --provider anthropic --auth native --model opus --effort high

# Pin a named work credential to this session only
kompile chat --provider anthropic --auth native --credential work --auth-scope session
```

### What Kompile configures automatically for Claude Code

Before spawning `claude`, Kompile prepares two things so Claude Code's file watchers see a stable config from turn 1:

- **`.claude/settings.local.json`**: Pre-configures Kompile's `PreToolUse` (`ShellMandateHook`) and `Stop` (`MemoryResponseHook`) hooks and allows project MCP servers before Claude starts watching the file.
- **`.mcp.json`**: Wires Kompile's MCP server (preserving any custom MCP servers you already declared in `.mcp.json`).

---

## Path 2: Anthropic Direct API (`--auth api-key`)

When you want Kompile's own agentic loop talking directly to `https://api.anthropic.com` (with full Enforcer, Judge, Subagents, and explicit prompt-cache control):

### 1. Store your API key

```bash
# Interactive masked prompt
kompile auth login anthropic

# Or pipe / reference an existing env var
printf '%s\n' "$ANTHROPIC_API_KEY" | kompile auth login anthropic --stdin --name work
kompile auth login anthropic --from-env ANTHROPIC_API_KEY
```

(`ANTHROPIC_API_KEY` is also honored directly as an environment fallback.)

### 2. Start chatting with prompt-cache control

```bash
kompile chat --provider anthropic --auth api-key --model claude-sonnet-4-5 \
  --prompt-cache-retention long
```

Use `--prompt-cache-retention long` (default extended tier), `short`, or `none` (or set `KOMPILE_CACHE_RETENTION`). Kompile activates explicit Anthropic cache breakpoints automatically via `ProviderPromptCacheCapabilities`.

---

## Path 3: Passthrough or Standalone Claude Code + Kompile MCP

### Managed or direct passthrough

```bash
# Kompile-managed TUI wrapping Claude Code with skills, MCP tools, and optional --rules
kompile chat --mode passthrough --agent claude --model sonnet

# Native Claude Code terminal with Kompile MCP injection + post-exit transcript/cost capture
kompile passthrough --agent claude
```

### Standalone Claude Code (`.mcp.json`)

Claude Code 2.x reads project-root `.mcp.json` directly. Add Kompile as a stdio server:

```json
{
  "mcpServers": {
    "kompile": {
      "command": "kompile",
      "args": ["mcp-stdio"]
    }
  }
}
```

Or run `kompile project open .` in a Kompile project to have `.mcp.json` registered automatically.

---

## What Kompile adds for Claude workflows

- **Multi-account switching**: Keep personal and work `claude-code` setup tokens or Anthropic API keys side by side with `kompile auth switch anthropic <name>` or per-session `--credential <name>`.
- **Deterministic tool guardrails**: Enforces Kompile's dedicated file/search/build tools over ad-hoc shell commands, plus read-before-edit and LSP checks.
- **Persistent cross-session memory**: Shared `memory` tool and semantic recall that survives across Claude, Codex, Antigravity, and direct-API sessions.
- **Subagents & quorum review**: Spawn parallel Claude or mixed-provider subagents (`task`, `multi_task`, `quorum_task`) with isolated logs and mandatory progress reports.
- **Live cost & quota visibility**: `/cost` and `/usage` inside chat, plus `kompile usage cost` across all past sessions.

## Common gotchas

- **Setup tokens are not API keys**: A token from `kompile auth login anthropic --oauth` (`claude setup-token`) is injected into `claude` as `CLAUDE_CODE_OAUTH_TOKEN` — it cannot be used as `ANTHROPIC_API_KEY` for `--auth api-key`.
- **Keep `.mcp.json` clean**: If you already maintain custom servers in `.mcp.json`, Kompile preserves them; never manually overwrite `.claude/settings.local.json` while a managed session is actively running.

## Next steps

- [Quickstarts by Audience](./quickstarts.md)
- [The Enforcer](../concepts/enforcer.md) and [The Judge](../concepts/judge.md)
- [MCP Tool Reference](../mcp/tools.md)
