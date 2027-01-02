# Start Here: Quick Start

Kompile is a **federated agent runtime** you can start in a single folder and scale across machines, AI providers, and messy data sources. Teams use it for two core jobs:

- **[24/7 Software Factories](./software-factories.md)** — coordinate a wide variety of agents across developer machines and build boxes to serve an engineering team continuously, using built-in tools to control execution, review code, and ship faster.
- **[Large-Scale Data Wrangling & High-Volume Catalogs](./data-wrangling-and-logistics.md)** — connect agents across messy product catalogs, merchant feeds, supplier spreadsheets, PIM/ERP exports, and PDFs (e-commerce, marketplaces, logistics, procurement, and similar item-heavy datasets), sort through ambiguous or overlapping types, run multi-hop reasoning, and leave inspectable reasoning traces so every agent shows its references.

This guide follows the natural progression: from your first session in a folder, to tailoring guardrails and wrangling messy data into a reasoned knowledge graph, to running 24/7 across long sessions and multiple federated machines.

> [!TIP]
> **Want a component-by-component escalation roadmap (`Chat → Kourier → Graph-Based Grounding / Coding Tools / Local Models`)?** Read **[Gradual Onboarding: Escalate One Component at a Time](./gradual-onboarding.md)** to see the exact trigger for adding each module — and when *not* to add one yet.

---

## First, the mental model: where things live

Kompile does not require a central server or workspace database. Everything lives in two folders on your machine (see **[Projects](./projects.md)** for the full layout):

```text
~/.kompile/                  # Your personal Kompile home: global defaults, provider sign-ins, and installed add-ons
my-project/                  # Any repository or folder on your machine
├── .kompile/                # Created automatically: this project's memory, guardrails, code index, drafts, and logs
├── AGENTS.md & .mcp.json    # Optional: standing agent instructions and MCP tool connections for external agents
└── data/crawls/             # Optional (with local-runtime): indexed documents and portable .kgraph knowledge graphs
```

Each piece has a single job:
- **`~/.kompile/`** holds settings that follow you across repositories (sign-ins, global preferences, saved transcripts, and installed add-ons).
- **`<project>/.kompile/`** is created automatically when you run Kompile in a folder and scopes [Persistent Memory](../concepts/memory.md), guardrails ([The Enforcer](../concepts/enforcer.md) and [Tool Hooks](../cli/hooks.md)), the [Local Code Index](../coding/code-index.md), and staged [Drafts](../coding/draft-workflow.md) to that project alone.
- **`AGENTS.md` & `.mcp.json`** are optional standard files at your repo root for repo-specific instructions and [MCP Integration](/mcp/) (Model Context Protocol — the standard interface Kompile uses to expose its tools to external coding agents).

Switching folders automatically switches memory, rules, code search, and indexed documents. In the browser UI ([The Web Harness](../concepts/web-harness.md), launched with `kompile chat --web`), you can open multiple project folders side by side and each stays isolated in its own directory.

### The harness is agent-configurable

You do **not** have to hand-edit configuration files or memorize slash commands to customize Kompile. Kompile exposes its own harness controls — setup diagnostics, [Subagent](../concepts/subagents.md) budgets, [Enforcer](../concepts/enforcer.md) guardrails, [Hooks](../cli/hooks.md), [Skills](../concepts/skill-manager.md), roles, and [Peers & Sources](../concepts/peers-and-sources.md) — as MCP tools, so you can describe what you want in plain English and let your agent inspect, preview, and apply changes for you (with dry-run previews and confirmation gates before anything changes).

---

## Stage 1: "I want to build something in a folder" (first lines of code)

> **Before you start (Prerequisites)**
> - **OS:** macOS, Linux, or Windows (PowerShell)
> - **Time:** ~3–5 minutes to first working session
> - **Account / model:** Bring any existing AI subscription or API key (Claude, ChatGPT/Codex, Gemini, Copilot, OpenRouter), **or** run offline open-weight models with `kompile install local-runtime` — no Kompile cloud account or central server required.

Install the lightweight native CLI (**`cli-harness`**), sign in once, open any folder, and start working:

```bash
# 1. Install the native Kompile CLI (macOS / Linux)
curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash

# 2. First-time onboarding (sign in to an LLM provider, detect existing agents, import chats)
kompile onboard

# 3. Open any folder and launch chat
cd /path/to/my-project
kompile chat                 # Terminal harness (or `kompile chat --web` for the local browser UI)
```

*(On Windows PowerShell, install with `irm https://raw.githubusercontent.com/GetKompile/kompile/main/install.ps1 | iex`. Prefer not to run a remote install script? Follow the **[Step-by-Step Manual Install](./manual-install.md)**, or see **[Installation & Updates](./installation.md)** for channels and offline mirrors.)*

> [!TIP]
> **Prefer a double-click Desktop App (no terminal required)?** Download native **[Desktop Apps (macOS, Windows & Linux)](./desktop-apps.md)** — verified `.dmg`, `.exe`, `.msi`, `.AppImage`, `.deb`, and `.rpm` installers (Tauri v2 or Thin Electron with WebGPU) that open the exact same local Web Harness (`:8081`) against your `~/.kompile` folder.

**Expected output after running `kompile chat`:**

```text
Kompile CLI Harness · Workspace: /path/to/my-project (.kompile initialized)
Provider: <your selected provider/model> · Tools: ready
Type a prompt, or /help for slash commands.
>
```

> [!TIP]
> **Safe Sandbox & Dry-Run Mode:** Kompile lets you preview changes before touching files or indexes — pass `dryRun: true` when crawling documents (`crawl_source` / `crawl_documents`), isolate risky code edits in staged **[Drafts](/coding/draft-workflow)** (`.kompile/drafts.git`) before applying to your working tree, and use `lsp action=rename dry_run=true` (the default) to preview refactors safely.

### Your first session
Ask Kompile to inspect your repo or write your first lines of code — for example: *"Scaffold a small CLI parser in `src/`, add a unit test, and run it."*

Behind the scenes, Kompile:
- Reads and edits files in `my-project` with managed tools and automatic diff tracking.
- Creates `my-project/.kompile/` automatically to store project memory, code indices, and session history.
- Lets you switch freely between the terminal (`kompile chat`) and browser (`kompile chat --web`) against the exact same folder and sessions.

> [!TIP]
> **Already using Codex, Claude Code, Antigravity (`agy`), Copilot, OpenCode, or Cursor?**
> - See **[Quickstarts by Audience](./quickstarts.md)** for provider-specific setup and recommended subagent models.
> - To keep using your external agent while giving it Kompile's folder-scoped tools, connect it over **MCP** (Model Context Protocol) by adding a `.mcp.json` in `my-project` (`command: "kompile"`, `args: ["mcp-stdio", "--work-dir", "/path/to/my-project"]`) — or wrap the agent directly in **passthrough mode** with `kompile chat --agent=claude-code`. See **[MCP Integration](/mcp/)**.

---

## Stage 2: "I've built something with the harness — now tailor it and add your docs"

Once you have real code and a few sessions under your belt, you can shape the harness around your workflow — either by **asking your agent directly** or by using interactive menus:

### Let the agent configure the harness for you
Because Kompile's internals are exposed through first-class MCP tools (`onboarding`, `project_config`, `enforcer_config`, `policy_enforce`, `hooks`, `judge_control`, `skill_manager`, `role_manager`, `sources`, `peer`), you can just ask in plain English:

- *"Inspect my Kompile setup and explain how subagents, guardrails, and LSP are configured."*
- *"Cap subagents to 3 workers, ban expensive models for workers, and save our Maven build command to project memory — preview the changes first."*
- *"Add a reusable skill for our release checklist and turn on the Enforcer for this repo."*

Safety rails are built in: configuration tools default to a dry-run preview (`dryRun=true`), require your explicit confirmation before changing guardrails or hooks, never expose raw secrets, and block subagents from weakening your rules. See **[Customizing the Harness Using an Agent](./customize-harness-with-agent.md)** for full examples. *(Prefer interactive terminal menus or direct slash commands? Use `kompile configure`, `/memory`, `/skills`, `/enforcer`, `draft`, `/cost`, and `/usage`.)*

### Bring your docs and local models into the folder (`local-runtime`)
When you also want to search PDFs, Office docs, Markdown, or URLs — or run local LLMs on your own machine — install the **`local-runtime`** add-on (one command, still zero servers):

```bash
kompile install local-runtime
```

Everything stays under `my-project/data/crawls/` and works in both `kompile chat` / `kompile chat --web` and `kompile mcp-stdio`:

- **Local hybrid search (RAG)**: `crawl_documents` and `crawl_source` parse and index 18+ formats (PDF, Office, Markdown, HTML, etc.) using local keyword (BM25) + dense vector search (`rag_search` / `knowledge_search`).
- **Portable `.kgraph` knowledge graphs, type sorting & reasoning traces**: Plain vector search finds passages that *sound* similar to a question, but breaks down on high-volume messy datasets — such as **e-commerce catalogs, marketplaces, logistics, procurement, and large-SKU feeds** — where item types are ambiguous or overlapping and answers require multi-hop reasoning. Crawling with `local-runtime` extracts named **entities** (products, SKUs, bundles, merchants, suppliers, warehouses, services, people) and typed **relationships** into a **`.kgraph` file** — a self-contained, portable archive storing entities, relationships, source excerpts, type schemas/fuzzy memberships, embeddings, and reasoning models right in your folder. Agents use [Ontologies, Type Schemas & Fuzzy Types](../concepts/ontologies-and-type-schemas.md) to reconcile ambiguous types, `ask_graph_query` / `ask_graph_verify` / `graph_reason` to run multi-hop reasoning, and [Reasoning Traces](../concepts/reasoning-traces.md) (`ask_graph_explain`) to examine the proof chain and show exact source references. *(See **[Data Wrangling & Messy Catalogs](./data-wrangling-and-logistics.md)**, **[Knowledge Graphs & Grounded Reasoning](../concepts/graphs-and-reasoning.md)**, and **[Walkthrough: Crawling PDFs & Querying Knowledge Graphs](./pdf-crawl-graph-walkthrough.md)**.)*
- **Local LLMs**: Download GGUF models from HuggingFace and serve them locally with `kompile local-models` (`--provider kompile-local`). See **[Local Models & `local-runtime`](/local-models/)**.

---

## Stage 3: "My conversations are getting too big — or I'm switching tools and models"

Long coding sessions inevitably hit context limits, fill disk with tool logs, or span multiple models and editors. Kompile handles all three inside the harness:

- **Summarize without losing context (`/compact` & `/auto-compact`)**: Run `/compact` (optionally with focus, e.g. `/compact keep the auth plan and failing test IDs`) or let `/auto-compact` trigger automatically near your model's real context window. Kompile summarizes older turns while keeping recent turns intact and re-loading active memories and skills so nothing important is forgotten. See **[Context Compaction](../concepts/compaction.md)**.
- **Inspect and reclaim disk space (`/gc`)**: Run `/gc` in chat (or open **`/storage`** in `kompile chat --web`) for a safe dry-run breakdown of transcripts, tool-call journals, process logs, and caches before opting in to cleanup. See **[Disk Space & `/gc`](../concepts/gc-and-storage.md)**.
- **Resume across models and external CLIs (`/resume` & `/import`)**: Pick up any saved conversation with `/resume` or `kompile resume-all`, switch providers mid-project with target-aware compaction, or import existing transcripts from Claude Code, Codex, Antigravity, Cursor, OpenCode, and more. See **[Import & Resume](../concepts/import-and-resume.md)**.
- **Archive huge transcripts without losing searchability (`/blob-store`)**: Connect an object or folder archive (S3/R2, mounted drive, or HTTP) so older transcripts pack out of local disk while remaining searchable across sessions.

---

## Stage 4: "I want to federate agents across systems for a 24/7 team"

You do **not** need a heavy central server just to coordinate agents across laptops, build machines, GPU workstations, and shared team storage:

- **Multi-project browser workspace (`kompile chat --web`)**: Supervise up to 64 concurrent chat panes across repositories or data workspaces side by side with live streaming, subagent controls, embedded terminals, storage controls, and remote browser access. See **[The Web Harness](../concepts/web-harness.md)**.
- **Direct encrypted machine pairing (`kompile peer`)**: Pair laptops, CI/build hosts, and GPU workstations over pinned TLS (`kompile peer`) with no central cloud server. From one machine, agents can search and read **memories, transcripts, skills, and files** on a paired peer without copying everything locally — and call local models hosted on a team workstation.
- **Unified sources (`/sources`)**: Register paired peers, S3/R2 `/blob-store` archives, shared folders (NFS/SMB), GitHub Releases, external agent CLIs, and enterprise connectors (ERP, Drive, Slack, Jira, Confluence, Email) in one place so every federated agent shares the same team skills, memories, and portable `.kgraph` knowledge bases.

Follow **[24/7 Software Factories](./software-factories.md)** for team engineering setup, **[Data Wrangling & Messy Catalogs](./data-wrangling-and-logistics.md)** for multi-system data pipelines, or **[Walkthrough: Connecting Peers & Remote Storage](./peer-walkthroughs.md)** for step-by-step machine pairing (and see **[Peers & Sources](../concepts/peers-and-sources.md)**).

---

## Recommended reading order in Getting Started

| Order | Page | What you'll learn |
|---|---|---|
| **0** | **[Gradual Onboarding (Chat → Kourier → Graphs)](./gradual-onboarding.md)** | Escalate one component at a time from plain Chat to Kourier (`:8085`) and branch by use case into Graph-Based Grounding, Coding Tools, or Local Models |
| **1** | **[24/7 Software Factories](./software-factories.md)** | Run a wide variety of agents across machines to serve a team 24/7, control execution, review code, and ship faster |
| **2** | **[Data Wrangling & Messy Catalogs](./data-wrangling-and-logistics.md)** | Wrangle high-volume messy data across e-commerce, logistics, and other item-heavy systems, sort ambiguous types, run multi-hop reasoning, and examine reasoning traces with references |
| **3** | **[SKUs, Logistics & Type Hierarchies](./sku-catalog-type-hierarchies.md)** | Vertical guide to modeling item category hierarchies, subclass inheritance, and fuzzy types in graphs so agents know what type an item is when answering questions |
| **4** | **[Worked Examples & Test Cases](./worked-examples.md)** | End-to-end platform walkthroughs with concrete prompts, MCP calls, a 1,870-SKU catalog test case, a 2,400-row invoice & transaction reconciliation test case, and a 24/7 software factory run |
| **5** | **[Installation & Updates](./installation.md)** | `cli-harness`, standalone companion overlays, `local-runtime`, `full`, release channels (`prerelease`/`stable`), and self-updates |
| **6** | **[Modular Companion Apps](./companion-modules.md)** | Add Contextual Intelligence (`:8083`), Crawl Manager (`:8082`), Model Staging (`:8090`), Pipeline Serving, or `local-runtime` on demand |
| **7** | **[Projects](./projects.md)** | How `<project>/.kompile/`, `.mcp.json`, and optional `kompile.project.json` organize folder-based projects |
| **8** | **[How a Session Works](./how-it-works.md)** | What a real session looks like: sign-in & model selection → chat or resume → how an agent turn runs |
| **9** | **[CLI vs. Web Harness](./cli-vs-web.md)** | Side-by-side comparison of terminal `kompile chat` and multi-project browser `kompile chat --web` |
| **10** | **[Standard Daily Workflow](./daily-workflow.md)** | Quota/cost visibility, reusable skills, staging edits with `draft`, and controlling subagents |

Browse **[Hands-On Walkthroughs](./walkthroughs.md)** for full step-by-step guides (subagents, customizing guardrails, peers, PDFs & `.kgraph`, Spins, and Extensions).

---

## Want dedicated Graph Explorer, Crawl Manager, Model Staging, or a shared team server?

Solo coding, folder-based persistence, the slim browser UI (`kompile chat --web` on `:8081`), local RAG, `.kgraph` reasoning, local models, and peer-to-peer memory/transcript sharing all run on `cli-harness` + `local-runtime`.

- **Need a standalone companion UI/service without running the full server?** Overlay **[Contextual Intelligence (`:8083`)](./companion-modules.md#quickstart-1-contextual-intelligence-8083)** (Graph Explorer, Fact Sheets, GraphRAG QA, OWL RL entailment, extraction controls), **[Crawl Manager (`:8082`)](./companion-modules.md#quickstart-2-crawl-manager-8082-shared-graph-authority)**, **[Model Staging (`:8090`)](./companion-modules.md#model-staging-8090)**, or **[Pipeline Serving](./companion-modules.md#pipeline-serving-pipeline-serving)** individually with `kompile install <component>`.
- **Need a multi-user or distributed deployment?** When you need the full `:8080` admin console, shared external databases (`pgvector`, Chroma, Vespa, Neo4j), scheduled multi-source crawls, enterprise OAuth connectors, or team messaging channels, head to **[Kompile Companion Apps](/server/)**.
