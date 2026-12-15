# Harness Deep Dive

Kompile's harness is the **federated agent runtime** that sits between a wide variety of AI agents (across machines, providers, and external CLIs) and your team's repositories, data systems, terminals, and quotas. Built for **24/7 software factories** and **large-scale messy data wrangling**, it is deliberately opinionated: instead of trusting prompts to enforce discipline, it combines **deterministic pre-tool enforcement**, **bounded coding & code-review tools**, **fail-closed verification**, **controlled subagent delegation**, **cross-machine federation**, and **evidence-backed reasoning and auditing**.

If you want the operational playbooks first, start with **[24/7 Software Factories](../getting-started/software-factories.md)** or **[Data Wrangling & Messy Catalogs](../getting-started/data-wrangling-and-logistics.md)**. For the design philosophy, read **[Why Kompile Is Opinionated](./opinionated-harness.md)**. Otherwise, use the map below to jump straight to the subsystem you need.

## How the harness fits together

```
┌─────────────────────────────────────────────────────────────────────────┐
│ Surfaces & Clients                                                      │
│   CLI TUI (kompile chat) · Web Harness (--web) · ACP v1 (Editors)       │
│   Passthrough CLIs (Claude, Codex, agy, OpenCode) · Mobile C ABI        │
└───────────────────────────────────┬─────────────────────────────────────┘
                                    │
┌───────────────────────────────────▼─────────────────────────────────────┐
│ Guardrails & Supervision                                                │
│   The Enforcer (deterministic pre-tool) · The Judge (post-turn/drift)   │
│   Reminders · Security & Permissions · Auditing & Provenance            │
└───────────────────────────────────┬─────────────────────────────────────┘
                                    │
┌───────────────────────────────────▼─────────────────────────────────────┐
│ Execution, Coordination & Intelligence                                  │
│   Subagents · Edit Coordinator & Message Bus · Monitors                 │
│   Persistent Memory · Graphs & Grounded Reasoning · Skills · Cost/Quota │
└─────────────────────────────────────────────────────────────────────────┘
```

## 1. Surfaces & Clients

Where you interact with Kompile and how external CLIs or editors connect to it:

| Page | What it covers |
|---|---|
| **[Why Kompile Is Opinionated](./opinionated-harness.md)** | Core design principles: mechanical guardrails over prompt-only advice, containment, and honest cost accounting |
| **[CLI Harness (TUI & Config)](./cli-harness.md)** | Terminal UI layout, status bar, keybindings, `/ui` presets, and `kompile configure` wizards |
| **[How the Chat REPL Works](./chat-repl.md)** | Turn loop internals, streaming, compaction, command routing, and session lifecycle |
| **[Web Harness](./web-harness.md)** | Multi-project browser workspace (`kompile chat --web`), bidirectional 3rd-party sessions, SSE controls, inline failed-turn diagnostics & live log viewer, `/logs` (local & mTLS peer logs), `/sources` (with Local & Peer Models controls), `/integrations`, `/channels`, `/insights`, `/storage`, and remote-ready embedded PTY terminal |
| **[Channels (Messaging Surfaces)](./channels.md)** | Connect Telegram, Slack, Discord, WhatsApp, and Email directly to harness agents with allowlists, in-channel `/status`/`/use`/`/cd` commands, and opt-in `channel` MCP delivery |
| **[ACP v1 (Server & Client)](./acp.md)** | Running Kompile as an Agent Client Protocol stdio server for Zed, JetBrains, Neovim, and Emacs |
| **[Custom Harness & Vendor Integration](./custom-harness-integration.md)** | Embedding or controlling Kompile programmatically (MCP stdio/daemon/HTTP, OpenAI `/v1` local models, CLI `--json`, ACP v1, C ABI) from your own harness or IDE |
| **[Installable Client Harnesses](./installable-harnesses.md)** | Installing and managing supported external agent CLIs directly from `/install` |
| **[Embeddable Mobile Harness (C ABI)](./mobile-embeddable-harness.md)** | Embedding Kompile's harness inside mobile and native host apps over its C ABI |

## 2. Guardrails & Supervision

How Kompile prevents destructive mistakes, catches drift, and preserves verifiable audit trails:

| Page | What it covers |
|---|---|
| **[Permission Model](./permission-model.md)** | Permissive Pi-like defaults (no per-command approval prompts or task classifiers) backed by live infinite-loop detection, Enforcer rules, resource lanes, and subagent budgets |
| **[The Enforcer](./enforcer.md)** | Deterministic pre-tool rules: dedicated tool routing, read-before-edit, Build/Script/Lane/Draft enforcers, and `/enforcer` wizard |
| **[The Judge](./judge.md)** | LLM-backed compliance checks, cross-turn `DirectionJudge` drift detection, `/judge` wizard, and diff-archive rollback |
| **[Reminders](./reminders.md)** | Persistent project and user behavioral reminders injected cleanly into turns |
| **[Security & Isolation](./security-and-permissions.md)** | OS/container containment, network exposure, secret hygiene, pinned-TLS peers, and workspace boundaries |
| **[Auditing & Provenance](./auditing.md)** | `/policy-enforce` transcript audits, `JudgementLog`, `tool_call_catalog`, `diff_index`, and `build_provenance` |

## 3. Delegation, Monitors & Sync

How Kompile runs background work, coordinates concurrent agents, and carries work across tools and machines:

| Page | What it covers |
|---|---|
| **[Subagents](./subagents.md)** | `task`, `multi_task`, `quorum_task`, vendor containment, `/subagent-config` caps, and mandatory `progress` reports |
| **[Edit Coordinator & Message Bus](./edit-coordinator-message-bus.md)** | File-level edit locks (`edit_coordinator`) and agent-to-agent coordination |
| **[Monitors & Reactive Wake-Ups](./monitors.md)** | Background process monitors, timers, and event-driven wake-ups without polling loops |
| **[Peers & Sources](./peers-and-sources.md)** | Encrypted TLS peer federation (`kompile peer`), `kompile sync`, and unified artifact/storage sources |
| **[Integrations (Workspace, Obsidian & ERP)](./integrations.md)** | Zero-env-var read-only connectors (`/#/integrations`, `/integrations`, `integrations` MCP) for Google, Microsoft, Notion, Atlassian, Reddit, Slack, Discord, Email, Obsidian + NoteSync, and 11 ERPs |
| **[Import, Resume & Vendor Switching](./import-and-resume.md)** | Importing transcripts from 11 external CLIs/IDEs, per-vendor resume (`claude`, `codex`, `agy`, `opencode`, `qwen`, `gemini`, `pi`, `kompile`), changing vendor mid-conversation (`/auth`, `/provider`, `/model`, `/model failover`), and `kompile resume-all` |

## 4. Memory, Context, Storage & Cost

How Kompile retains durable knowledge, compacts long sessions, manages disk usage, grounds claims, reuses procedures, and tracks spend:

| Page | What it covers |
|---|---|
| **[Persistent Memory](./memory.md)** | Project and global memory files, typed memories, semantic recall, and `MEMORY.md` hygiene |
| **[Context Compaction (`/compact` & `/auto-compact`)](./compaction.md)** | Model-aware auto-compaction, manual `/compact`, reviewed scope retirement, and post-compaction memory/skill reload |
| **[Disk Space, Storage & Garbage Collection (`/gc`)](./gc-and-storage.md)** | Safe dry-run disk reports, lossless archive compression, cleanable vs. protected stores, `gc-config.json`, and Web `/storage` |
| **[Graphs & Grounded Reasoning](./graphs-and-reasoning.md)** | Portable `.kgraph` knowledge graphs, OWL-RL/Datalog/PSL/MEBN reasoning, and verifiable derivation trails |
| **[Agent Skill (`SKILL.md`)](./agent-skill.md)** | Public skill specification (`https://getkompile.github.io/kompile/SKILL.md`) that teaches any agent how to operate Kompile |
| **[Skills & Skill Manager](./skill-manager.md)** | Creating, discovering, and invoking reusable task skills with `skill_manager` |
| **[Cost & Quota Estimation](./cost-estimation.md)** | `PER_TOKEN` / `PLAN` / `UNKNOWN` billing buckets, `ModelPriceCatalog`, cache-write TTLs, and `/usage` + `/cost` telemetry |

## Where to go next

- **Want to configure these interactively right now?** Follow **[Customizing the Harness With an Agent](../getting-started/customize-harness-with-agent.md)**.
- **Looking for Kompile's code-intelligence tools (`lsp`, `code_index`, `draft`)?** Go to **[Coding Tools Overview](/coding/)**.
- **Looking for document crawling, RAG pipelines, and knowledge-graph concepts?** See **[Core Platform & Knowledge Concepts](/concepts/)**.
