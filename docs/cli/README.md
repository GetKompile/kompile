# CLI, Slash Commands & Workflows

The `kompile` CLI is the main entry point for everything: interactive coding chat, browser harness hosting, configuration wizards, guardrails, extensions, spins, peer sync, local models, document ingestion, and application builds.

> [!TIP]
> **Start with interactive wizards — you don't need to memorize flags.** Inside `kompile chat`, bare commands such as `/config`, `/enforcer`, `/judge`, `/subagent-config`, `/hooks`, `/resources`, `/workflow`, `/auth`, and `/model` open numbered interactive menus. From your shell, `kompile onboard` and bare `kompile configure` do the same.
>
> Looking for terminal UI layout, keybindings, and `/ui` presets? See **[The CLI Harness: Terminal UI, Navigation & Configuration](../concepts/cli-harness.md)**.

## In this section

| Group | Pages | Best starting point for… |
|---|---|---|
| **Chat, Wizards & Auth** | **[Slash Commands (`/`)](slash-commands.md)** · **[Interactive Workflows](workflows.md)** · **[Chat & Harness](chat.md)** · **[Headless & Streaming (`exec`)](streaming-and-headless.md)** · **[Authentication](auth.md)** | Daily terminal/web chat, non-interactive `exec` / `stream-json` scripting, multi-agent workflows, and OAuth/API-key credentials |
| **Guardrails, Hooks & Resources** | **[Policy Enforcer](enforcer.md)** · **[Policy Audits (`/policy-enforce`)](policy-enforce.md)** · **[Hooks (`/hooks`)](hooks.md)** · **[Resource Policies (`/resources`)](../resource-policies.md)** | Locking down project rules, auditing transcripts, pre/post tool hooks, and concurrency lanes |
| **Extensions, Spins & Peer Sync** | **[Extensions & Plugins](extensions.md)** · **[Spins](spins.md)** · **[Peer Sync](../cli-peer-sync.md)** | Adding custom tools/JAR plugins, packaging personas, and syncing across hosts |
| **Data, Models & Platform** | **[Ingestion](ingestion.md)** · **[Models](models.md)** · **[Graph](graph-commands.md)** · **[Knowledge](knowledge.md)** · **[Pipelines](pipelines.md)** · **[App](app-commands.md)** · **[Build App](build-app.md)** · **[Sessions](sessions.md)** · **[Manage](manage.md)** · **[SDK](sdk.md)** · **[Cloud](cloud.md)** | Crawling docs, managing local models, querying graphs, and operating Kompile servers |

## Command groups

| Command | Description |
|---------|------------|
| `kompile onboard` | First-run onboarding wizard (harnesses, auth, conversation import, peers) |
| `kompile explain` | Inspect installed harnesses, auth, subagents, limits, LSP, peers, and MCP |
| `kompile update` | Self-update managed distributions and switch channels (`kompile update channel`) |
| `kompile doctor` | Run environment and distribution diagnostics |
| `kompile project` | Create, open, manage projects |
| `kompile build app` | Generate RAG applications from presets or custom module selection |
| `kompile build dist` | Build canonical platform distribution archives |
| [`kompile spin`](spins.md) | Build installable personas with prompts, MCP tools, and optional models |
| [`kompile extension`](extensions.md) | Install and inspect process extensions, Java plugin SPI, custom tools, skills, roles, and hooks |
| [`kompile chat`](chat.md) | Direct LLM chat, server-connected RAG chat, or agent passthrough |
| [`kompile exec`](streaming-and-headless.md) | Non-interactive one-shot and `stream-json` streaming mode (like `claude -p` / `opencode run` / `codex exec`) |
| [`kompile acp`](../concepts/acp.md) | Run Kompile CLI chat as an Agent Client Protocol (ACP) v1 stdio server for editors (Zed, JetBrains, Neovim, Emacs) |
| [`/` Slash Commands](slash-commands.md) | Complete reference of interactive `/commands` inside chat & passthrough |
| [Interactive Workflows](workflows.md) | Workflow teams, subagent delegation, loops, judge audits, resource admission, GC |
| `kompile ingest` | Upload files, register directories, add URL sources |
| `kompile run` | Download and run a local LLM with OpenAI-compatible API |
| `kompile model` | Download, convert, list, export, import models |
| `kompile configure` | Interactive configuration wizards |
| [`kompile auth`](auth.md) | Manage LLM credentials, conversational channels, source OAuth, and sync connections |
| `kompile mcp` / `kompile mcp-stdio` | Manage custom MCP servers and expose Kompile MCP tools via stdio |
| `kompile serve` | Run a shared MCP daemon over Unix socket |
| [`kompile enforcer`](enforcer.md) | Policy-governed agent execution |
| [`kompile peer` / `kompile sources`](../concepts/peers-and-sources.md) | Encrypted TLS peer federation, unified harness sources (blob stores, GitHub Releases, dirs), and cross-machine sync |
| `kompile agent` | Agent workflows and tasks (`kompile auth channel` manages channels) |
| `kompile app` | Manage a running server (ingest, index, crawl, jobs, graph) |
| `kompile graph` | Knowledge graph operations (nodes, edges, traverse, search) |
| `kompile code-index` | Local code search with live re-indexing |
| `kompile perf` | Model performance analytics and leaderboards |
| `kompile web` | Launch installed web apps (`kompile web --app contextual-intelligence\|crawl-manager`) |
| `kompile install` / `uninstall` | Install standalone companions (`contextual-intelligence`, `crawl-manager`, `local-runtime`, `model-staging`, `pipeline-serving`) or dev dependencies (GraalVM, Maven, Python) |
| `kompile bootstrap` | Initialize `~/.kompile` directory |
| `kompile info` | Show system and environment information |
