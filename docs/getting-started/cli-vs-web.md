# Getting Started: CLI vs. Web Harness

Kompile gives you two first-class ways to drive the exact same AI coding harness: directly in your **terminal (`kompile chat`)** or in a **multi-project browser workspace (`kompile chat --web`)** — plus lightweight **[Desktop Apps (Tauri v2 & Thin Electron)](./desktop-apps.md)** that wrap the Web Harness with a native tray icon, global shortcut, native folder picker, and companion app windows.

Both ship in the default Kompile installation and share the **exact same engine, credentials, transcripts, [Persistent Memory](../concepts/memory.md), [Enforcer](../concepts/enforcer.md) rules, [Judge](../concepts/judge.md) checks, and [Subagent](../concepts/subagents.md) policies** (stored in your Kompile home folder `~/.kompile/` and per-repo `<project>/.kompile/` — see **[Projects](./projects.md)**). You never lock yourself into one — you can start a session in the browser and resume it in the terminal (or vice versa) at any time.

---

## Side-by-side comparison

| Dimension | CLI Harness (`kompile chat`) | Web Harness (`kompile chat --web`) |
|---|---|---|
| **Launch command** | `kompile chat` | `kompile chat --web --open-browser` |
| **Best for** | Terminal-native workflows, SSH/tmux, vim/neovim side-by-side, scripts & CI pipelines, direct native passthrough TUIs | Managing multiple repos/chats in parallel, visual diffs/insights/disk auditing, zero-config browser onboarding, LAN/tablet/mobile monitoring |
| **Multi-project concurrency** | One repo per terminal window (batch-recover all windows with `kompile resume-all`) | Up to **64 concurrent chat panes** across multiple projects (16 concurrent CLI workers by default, configurable up to 64) |
| **Provider setup** | `kompile auth login <provider>` or `kompile chat --setup` | Zero-config launch — configure providers, named accounts, and failover ladders in `/settings` |
| **Live controls** | `Ctrl+B` backgrounding, queued follow-ups, `/processes`, `Escape` stop | Same controls via buttons & shortcuts, plus inline failed-turn diagnostics & live log viewer, dedicated **`/logs`** tab (local + remote peer logs with raw downloads), **Cancel wake-up**, per-child composers, and live SSE timeline **Follow** |
| **Disconnect & reload behavior** | Runs in your terminal/tmux session | Browser reload or laptop/phone sleep detaches only the UI; **bounded SSE replay** reconnects automatically without duplicating prompts |
| **Native vendor CLIs** | Full native TUI passthrough (`kompile passthrough --agent claude\|codex\|agy\|opencode`) or managed passthrough | Managed web chat, **bidirectional native external sessions** (`/native/open` with live transcript polling, vendor thinking, and expandable **Session Metadata**), plus an **embedded interactive PTY terminal** inside `/chat` (works from LAN/remote browsers) |
| **Automation / CI** | First-class (`--prompt "..." --output-format stream-json`, `kompile -p "..."`) | Interactive UI (use CLI for headless automation) |
| **Observability, integrations & disk tools** | `/cost`, `/usage alarms`, `/stats`, `/gc`, `/test-milestones`, `/progress-reports`, `kompile peer logs` | Dedicated tabs: **`/insights`**, **`/processes`**, **`/logs`**, **`/sources`**, **`/integrations`**, **`/channels`**, and **`/storage`** — plus one-click **Start** pills for Coding Tools & Contextual Intelligence |

---

## Path A: Start in the terminal (CLI Harness)

Choose the CLI when you live in a terminal, work over SSH/tmux, want direct passthrough to Claude Code / Codex / Antigravity / OpenCode, or run headless jobs in scripts.

### 1. Authenticate a provider

```bash
# Pick any provider (examples)
kompile auth login openai --oauth          # ChatGPT / Codex subscription
kompile auth login anthropic --oauth       # Claude setup-token
kompile auth login agy                     # Antigravity (Google login)
kompile auth login github-copilot          # GitHub Copilot device OAuth
kompile auth login openrouter              # OpenRouter API key
```

*(See [Quickstarts by Audience](./quickstarts.md) for every vendor's exact login flags and model routing.)*

### 2. Start chatting in your repository

```bash
cd /path/to/your/repo

# Interactive first-time picker (provider + live model discovery)
kompile chat --setup

# Standard Kompile agentic chat
kompile chat

# Or wrap an existing coding CLI with Kompile MCP tools + guardrails
kompile chat --mode passthrough --agent claude
kompile chat --mode passthrough --agent codex

# Or run a one-shot headless turn for CI / scripts
kompile chat --prompt "Audit src/auth for race conditions" --output-format stream-json
```

### 3. Essential terminal shortcuts & commands

- **`Ctrl+B`** — move a running blocking subagent to the background so you can keep working.
- **`/resume`** or **`kompile resume`** — browse and resume past sessions across all 11 external CLI/IDE adapters.
- **`kompile resume-all`** — restore all recently active terminal chat windows after a reboot or crash.
- **`/subagent-config`** & **`/workflow`** — pin economical worker models, ban expensive frontier models from subagents, and build multi-model teams.

---

## Path B: Start in the browser (Web Harness)

Choose the Web Harness when you want a multi-project workspace, visual activity/log inspection, clickable failover and storage editors, or LAN access from another machine or tablet — with zero pre-configuration required.

### 1. Launch the Web Harness

```bash
cd /path/to/your/repo

# Default: LAN-accessible multi-project workspace on :8081
kompile chat --web --open-browser

# Pick a specific port (or 0 for automatic)
kompile chat --web --web-port 9081

# Single-project view only (no multi-project sidebar)
kompile chat --web --single-chat
```

`kompile chat --web` starts immediately even before you have logged into a provider and prints the local/LAN URL.

![Kompile Web Harness multi-project workspace](/images/web-harness/workspace-landing.png)

*See **[The Web Harness](../concepts/web-harness.md)** for a full visual tour of every tab — chat setup, slash commands, embedded CLI terminal, Dashboard & Cost, Processes, Logs, Sources & Peers, Integrations, Channels, Built-In Evals, Models & Post-Training Studio, Storage, and Connections.*

### 2. Configure providers & add projects in the browser

1. Open **`/settings`** to connect provider API keys, switch named accounts, and configure **`/subagent-config`** or **`/model failover`** ladders (draft editors validate routes atomically and never echo secrets).
2. Your launch folder is registered automatically. Click **Add Project** in the sidebar to register additional absolute repository paths on the host (persisted in `~/.kompile/chat-workspace.json`).
3. Open up to **64 independent chat panes** — switching tabs keeps background chats streaming in parallel.

### 3. Explore the Web Harness tabs

| Tab | What you get |
|---|---|
| **`/chat`** | Multi-project workspace, `/` slash-command palette, **bidirectional 3rd-party CLI sessions** with live polling & **Session Metadata** header, live local-model load status & template-derived thinking levels, structured failed-turn error diagnostics with an **inline live log viewer**, usage regression alarm alerts, live streaming controls (`Ctrl+B`, queued `Enter` follow-ups, `Escape` stop), and an **embedded PTY terminal** |
| **`/insights`** | **Dashboard & Cost**: cross-session judge verdicts, tool calls, project-scoped `/test-milestones`, week-over-week usage regression alarms (`/usage alarms`), and headless `/cost` queries |
| **`/processes`** | Live tasks, subagents (with per-child follow-up/cancel), running & recent commands, **Cancel wake-up** monitors, and live SSE timeline **Follow** |
| **`/logs`** | Dedicated top-level log browser for local harness, CLI, LLM-failure, transcript, subprocess, and model-serving logs **plus authenticated remote peer logs** — with search/grep and complete raw file downloads |
| **`/sources`** | External source & external-harness discovery/sync, `kompile peer` management & artifact transfers, and **Local & Peer Models** controls (sizing, diagnostics & serving log level, stale-setting drift detection with one-click **Restart**, and direct log links) |
| **`/integrations`** | Read-only workspace, Obsidian + NoteSync, Notion, and ERP connectors — inspect status, configure sync schedules, test, pull, and trigger sync |
| **`/channels`** | Connect and manage Telegram, Slack, Discord, WhatsApp, and Email messaging surfaces with allowlists and agent routing |
| **`/storage`** | Visual project-aware disk breakdown of `~/.kompile` and your project, `kompile gc` cleanup, session pin/restore, and retention policies |
| **`/settings`** | Provider authentication, named account switching, failover ladders, subagent caps, and saved child conversation resume (also accessible from the header gear dialog without leaving chat) |

*(When **Coding Tools** or **Contextual Intelligence** is installed, the top bar automatically surfaces a one-click **Start** pill or external link that follows your browser's host.)*

> [!TIP]
> **Resilient to reloads & sleep:** Closing a tab or putting your laptop/phone to sleep only detaches the browser socket — the CLI worker keeps running. Reopening the page automatically replays missed SSE events from the bounded replay buffer (`HarnessReplayBuffer`) and reattaches live.

---

## Using CLI and Web together

Because the Web Harness drives the real `kompile` CLI child process under the hood, both surfaces share one source of truth:

- **Shared transcripts (`~/.kompile/conversations/`)**: Start a refactor in the browser, close the tab, and continue it in your terminal with `kompile chat --continue` or `kompile resume` — or browse your terminal, Claude Code, Codex, Antigravity, and OpenCode sessions directly from the Web Workspace sidebar.
- **Shared configuration & memory**: Provider accounts, `subagent-config.json`, `SessionModelLadder` failover rungs, and persistent `memory` entries stay identical across CLI and Web.
- **Add modular companions anytime**: Install **`local-runtime`** (`kompile install local-runtime`) for local models, dense embeddings, and folder-local `.kgraph` reasoning; **`coding-tools`** (`kompile install coding-tools`) for PR/diff review; **`contextual-intelligence`** (`kompile install contextual-intelligence`) for Graph Explorer, Fact Sheets, and GraphRAG QA; or **`crawl-manager`** (`kompile install crawl-manager`) for managed document ingestion. Running companions appear automatically in the Web Harness top bar (with one-click **Start** pills when installed but stopped), and graph reasoning traces stream inline onto chat messages.

---

## Next steps

- **Step-by-step agent & remote sign-in walkthroughs**: See **[Walkthroughs: Starting an Agent & Signing In to a Remote Agent](./agent-walkthroughs.md)** for full CLI and Web Harness flows (including remote SSH `--manual` / device-code OAuth and the Web **Provider Accounts & Sign-In** dialog).
- **How a session & turn work**: See **[How a Kompile Session Works](./how-it-works.md)** for what you see from `kompile chat` / `kompile resume` through how a standard agent turn pulls memories, reminders, tools, and verification.
- **Surface deep dives**: Read **[The CLI Harness (TUI, Navigation & Configuration)](../concepts/cli-harness.md)** for the terminal UI outline, menu navigation, `/ui` display presets, and `kompile configure` — or **[The Web Harness](../concepts/web-harness.md)** for browser session replay, embedded interactive terminals, and CLI↔Web parity.
- **Pick your provider**: Jump to **[Quickstarts by Audience](./quickstarts.md)** for Codex, Claude, Antigravity (`agy`), GitHub Copilot, OpenCode, OpenRouter, Fireworks AI, Together AI, or Local Models.
- **Move sessions across tools**: See **[Import & Resume](../concepts/import-and-resume.md)** for all 11 external CLI/IDE adapters and cross-agent handoff.
- **Understand the harness**: Read **[Why Kompile Is Opinionated](../concepts/opinionated-harness.md)**.
