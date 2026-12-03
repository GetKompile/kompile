# CLI Reference

The `kompile` CLI is the main entry point for everything: project management, building applications, chatting, ingesting documents, running models, and connecting AI agents to your data.

> [!TIP]
> **Looking for the terminal UI layout, menu navigation, keybindings, `/ui` presets, and `kompile configure` overview?** See **[The CLI Harness: Terminal UI, Navigation & Configuration](../concepts/cli-harness.md)** (or **[CLI vs. Web Harness](../getting-started/cli-vs-web.md)** if you are deciding between terminal and browser).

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
| `kompile install` / `uninstall` | Manage dependencies (`local-runtime`, GraalVM, Maven, Python) |
| `kompile bootstrap` | Initialize `~/.kompile` directory |
| `kompile info` | Show system and environment information |
