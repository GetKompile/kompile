# Hands-On Walkthroughs

Once Kompile is installed and you have run your first session ([Quick Start](/getting-started/)), use these step-by-step guides to stand up a **federated agent runtime** across machines and data systems — whether you are building a **24/7 team software factory** or **wrangling messy high-volume catalogs and item-heavy datasets** (e-commerce, marketplaces, logistics, procurement) with verifiable reasoning traces.

## Pick your goal

| If you want to… | Start with | Time | What you will build or configure |
|---|---|---|---|
| **See the complete local pipeline: small model + `local-runtime` → `.kgraph` → hybrid reasoning & decision support** | **[Small Local Model + Knowledge Graph Decision Support](./small-model-local-reasoning.md)** | ~10 min | End-to-end offline workflow connecting a small local model to document/table crawling, `.kgraph` construction, hybrid reasoning, proof traces, and Contextual Intelligence (`:8083`) |
| **Walk through concrete end-to-end examples & test cases (Large SKUs & Invoices)** | **[Worked Examples & Test Cases](./worked-examples.md)** | ~10 min | 1,870-SKU catalog test case, 2,400-row invoice & transaction reconciliation test case, 24/7 software factory run, and cross-system incident fix |
| **Run a 24/7 team software factory with diverse agents & built-in code review** | **[24/7 Software Factories](./software-factories.md)** | ~10 min | Mixed agent fleets across machines, Enforcer/edit locks/resource lanes, staged Drafts, Diff Index, fail-closed LSP, and quorum reviews |
| **Wrangle messy data & high-volume catalogs (e-commerce, logistics, SKUs) with type sorting and traces** | **[Data Wrangling & Messy Catalogs](./data-wrangling-and-logistics.md)** | ~10 min | Multi-system ingestion, schema/ontology/fuzzy-type reconciliation, multi-hop graph reasoning, and inspectable reasoning traces with references |
| **Start chatting, sign in remotely (SSH/headless), or switch between CLI and browser** | **[Starting & Remote Sign-In Walkthroughs](./agent-walkthroughs.md)** | ~5 min | First agent run, remote OAuth / device-code / API-key sign-in over SSH, and launching `kompile chat --web` |
| **Configure guardrails, subagent budgets, hooks, and project rules interactively** | **[Customizing the Harness With an Agent](./customize-harness-with-agent.md)** | ~10 min | Numbered interactive wizards (`/enforcer`, `/judge`, `/subagent-config`, `/hooks`, `/resources`), per-repo [Projects](./projects.md) files (`.kompile/`), and reusable [Workflows](../cli/workflows.md) |
| **Delegate research, parallel edits, and quorum reviews to governed child agents** | **[Hands-On Guide to Subagents](./subagent-walkthrough.md)** | ~10 min | [Subagent](../concepts/subagents.md) caps & failover, `task` / `multi_task` / `quorum_task`, live Process & Subagent Browser, `subagent_resume`, custom `/roles`, and `/subagent-breakdown` |
| **Connect Telegram, Slack, Discord, WhatsApp, or Email to Kompile agents** | **[Connecting Channels Walkthrough](./channel-walkthroughs.md)** | ~10 min | Bot/app setup, allowlists, multi-connection `/#/channels`, live session pinning (`!sessions`/`!attach`), Telegram pairing, Slack Socket Mode, Discord, WhatsApp webhooks, Email IMAP/SMTP |
| **Build grounded support bots on Slack, Email, Discord, Telegram, or WhatsApp** | **[Building Support Bots With Channels](./support-bot-tutorials.md)** | ~15 min | Isolated support workspace, read-only `support-bot` custom agent (`.kompile/agents/`), `.kgraph` Fact Sheet grounding, internal IT helpdesk, customer order/return email bot, community Discord bot, VIP Telegram & WhatsApp field support |
| **Connect Google, Microsoft, Notion, Atlassian, Reddit, Obsidian & 11 ERPs** | **[Connecting Integrations Walkthrough](./integrations-walkthrough.md)** | ~10 min | Zero-env-var `/#/integrations` manager, OAuth app registration, 1-click dry-run Test Read, Obsidian deterministic extraction & NoteSync, 11 ERPs, and bilateral credential sharing with Channels |
| **Share memories, transcripts, artifacts, or remote models across two machines** | **[Connecting Peers & Remote Storage](./peer-walkthroughs.md)** | ~10 min | Pinned-TLS [Peer](../concepts/peers-and-sources.md) pairing (`kompile peer`), `kompile sync`, and S3/R2/blob-store `kompile sources` |
| **Graduate from flat `AGENTS.md` / `MEMORY.md` files to a ranked, enforced, self-cleaning memory stack** | **[From Flat Markdown "Memory" to a Full Harness Memory Stack](./markdown-memory-to-harness-walkthrough.md)** | ~8 min | Side-by-side comparison + 5-stage walkthrough: `discover_harnesses`, typed Markdown + `supersedes`, `<memory_context>`, BM25/semantic recall, turn-end memory gate, `ambient_garden`, peer sync, and `.kgraph` |
| **Use Kompile as a memory, graph & connector layer for Hermes Agent** | **[Connecting Hermes Agent to Kompile](./hermes-memory-layer.md)** | ~5 min | Standard MCP (`kompile mcp-stdio` or `kompile serve --port`), filtered `tools.include`, dense local embeddings, `.kgraph` verification, and `kompile -p` delegation |
| **Add standalone Contextual Intelligence (`:8083`), Crawl Manager (`:8082`), Model Staging (`:8090`), or Pipeline Serving** | **[Modular Companion Apps Quickstart](./companion-modules.md)** | ~5 min | Add independent companion apps onto Kompile, auto-detect them from CLI/Web Chat (`:8081`), and share the `:8096` graph-matrix authority |
| **Crawl PDFs into a queryable, verifiable knowledge graph (local or remote)** | **[Crawling PDFs & Querying Knowledge Graphs](./pdf-crawl-graph-walkthrough.md)** | ~10 min | Local (`local-runtime`) vs. server (`kompile-app`) PDF + scanned-PDF crawls into portable [Knowledge Graphs](../concepts/graphs-and-reasoning.md) |
| **Package a curated agent persona with prompts, tools, and optional models** | **[Building a Kompile Spin](./spin-walkthrough.md)** | ~15 min | Reusable [Spins](../cli/spins.md) (`kompile.spin.yaml`), bundled prompts/skills/MCP config, and installable `kompile spin` archives |
| **Inspect, enable, or install ready-made extensions** | **[Managing Extensions](../cli/extensions.md)** | ~5 min | Built-in capability groups and prebuilt extension packages |

## Companion module walkthroughs (what each does, how it works, what it requires)

Every optional Kompile companion overlays onto a slim `cli-harness` install (`kompile install <component>`). Pick the walkthrough for the module you want to add:

| Module | Walkthrough | What It Does | Core Requirements |
|---|---|---|---|
| **Contextual Intelligence (`:8083`)** | **[Contextual Intelligence Overview & Walkthroughs](./contextual-intelligence-walkthrough.md)** | 8-tab workspace: Graph Explorer, `.kgraph` & Fuzzy Types (`/kgraph` + activation), Fact Sheets with 5-mode source ingestion/connectors & `.kgraph` attach/fork/export, GraphRAG QA (`/ask`), OWL-RL ontologies, extraction controls, PSL/MEBN/FOL reasoning, live refresh, and peer switching | Kompile CLI + `local-runtime` (for local compute); optional `:8082` Crawl Manager |
| **Crawl Manager (`:8082`)** | **[Crawl Manager Walkthrough](./crawl-manager-walkthrough.md)** | Managed document/connector crawl pool, schedules, chunk/vector browser, and shared `:8096` graph-matrix authority | Kompile CLI + disk/memory for indexed docs; optional LLM credentials or Model Staging (`:8090`) |
| **Local Runtime (`local-runtime`)** | **[Local Runtime Walkthrough](./local-runtime-walkthrough.md)** | Folder-local dense embeddings, hybrid RAG, 18+ document loaders, `.kgraph` reasoning, and local open-weight models (no server) | Kompile CLI + disk/memory for local models (auto-configured for your machine) |
| **Model Staging (`:8090`)** | **[Model Staging Walkthrough](./model-staging-walkthrough.md)** | HuggingFace downloads, format conversion (`ONNX`/`TF`/`GGUF`/`SafeTensors` → `.sdz`), optimization, PEFT/abliteration, OpenAI `/v1` serving | Kompile CLI + disk/memory for model weights; optional `HF_TOKEN` & `:8080` callback |
| **Pipeline Serving (`pipeline-serving`)** | **[Pipeline Serving Walkthrough](./pipeline-serving-walkthrough.md)** | Isolated execution of versioned `SequencePipeline`, `GraphPipeline`, `VLM_DOCUMENT`, and `CHAT_MODEL` pipelines | Kompile CLI + model bindings (or chat provider credentials for `CHAT_MODEL`-only chains) |

## Recommended progression

If you are setting up Kompile for a team or a long-lived codebase, work through the walkthroughs in order:

```
1. Starting & Remote Sign-In   → get authenticated on local or remote machines
2. Customize With an Agent     → lock in enforcer, judge, and subagent budgets
3. Hands-On Subagents          → delegate research, parallel edits, and quorum reviews safely
4. Peers & Remote Storage      → sync memory, transcripts, and artifacts across hosts
5. Extensions & Plugins        → add repo-specific tools, hooks, or prebuilt extensions
6. Kompile Spins               → bundle your setup into a shareable installable persona
```

## Before and after these walkthroughs

- **Haven't installed or picked a provider yet?** Start with **[Quick Start](/getting-started/)** or **[Quickstarts by Audience](./quickstarts.md)** (Codex, Claude, Antigravity `agy`, GitHub Copilot, OpenCode, OpenRouter, Fireworks, Together, or Local Models).
- **Want the architecture behind what these walkthroughs configure?** Continue to the **[Harness Deep Dive Overview](../concepts/harness.md)**.
- **Want the full command and file reference?** Jump to **[CLI Overview](/cli/)** or **[Configuration Reference](/configuration/)**.
