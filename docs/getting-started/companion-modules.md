# Modular Companion Apps Quickstart

Kompile installs by default with the core **`cli-harness`** (terminal chat, [MCP](/mcp/) server, [Code Index](../coding/code-index.md) / [LSP](../coding/lsp.md), and the [Web Harness](../concepts/web-harness.md) on **`:8081`**). You never have to install the full enterprise server just to schedule recurring tasks, browse a knowledge graph, schedule crawls, stage models, or serve pipelines.

Instead, every capability ships as an independent **companion add-on** that you can add to an existing install with a single `kompile install <component>` command — and upgrade independently. *(Not sure which companion to add first? Follow **[Gradual Onboarding: Escalate One Component at a Time](./gradual-onboarding.md)** for the `Chat → Kourier → Graph-Based Grounding / Coding Tools / Local Models` progression.)*

---

## Which component do I need?

| Component | Install Command | Default Port / Binary | What It Gives You & Walkthrough |
|---|---|---|---|
| **CLI & Web Harness** *(default)* | `install.sh` / `install.ps1` | `kompile` / `:8081` (`kompile chat --web`) | Interactive coding harness, [MCP](/mcp/) server, multi-project [Web Harness](../concepts/web-harness.md), embedded terminal, [LSP](../coding/lsp.md), [Enforcer](../concepts/enforcer.md), [Judge](../concepts/judge.md), [Subagents](../concepts/subagents.md), [Peers](../concepts/peers-and-sources.md) |
| **Kourier** | `kompile install kourier` | `:8085` (`kompile web --app kourier`) | Multi-peer scheduling, calendar reminders, recurring headless agent tasks (`kourier` MCP tool), blocked & concluded agent event cards, shared inbox triage, and one-click jump into persistent Web Harness (`:8081`) chats — **[Gradual Onboarding](./gradual-onboarding.md#level-2-escalate-from-interactive-chat-to-async-operations-with-kourier-8085)** |
| **Contextual Intelligence** | `kompile install contextual-intelligence` | `:8083` (`kompile web --app contextual-intelligence`) | 8-tab workspace for Graph Explorer, **`.kgraph` & Fuzzy Types (`/kgraph`)** with workspace-wide activation, **[Fact Sheets](../concepts/fact-sheets.md) & harness-backed source ingestion/connectors/fork/export**, GraphRAG QA (`/ask`), [Ontologies & OWL-RL](../concepts/ontologies-and-type-schemas.md), Extraction Controls, [Grounded Reasoning](../concepts/graphs-and-reasoning.md), Live SSE refresh, and `/api/interop` peer switching — **[Walkthrough](./contextual-intelligence-walkthrough.md)** |
| **Coding Tools** | `kompile install coding-tools` | `:8084` (`kompile web --app coding-tools`) | Lightweight PR/diff browser and code-review UI over [Diff Index](../coding/diff-index.md), staged [Drafts](../coding/draft-workflow.md), conversation diffs, [Code Index](../coding/code-index.md), builds, scripts, and [Test Milestones](../coding/test-milestones.md) |
| **Crawl Manager** | `kompile install crawl-manager` | `:8082` (`kompile web --app crawl-manager`) | Managed document & connector [Crawl Jobs](../concepts/crawl-jobs.md), ingestion/indexing UI, schedules, chunk/vector inspection, and live Graph-Matrix authority (`:8096`) — **[Walkthrough](./crawl-manager-walkthrough.md)** |
| **Local Runtime** | `kompile install local-runtime` | Built-in local engine | Folder-local embeddings, hybrid search, document OCR, local `.kgraph` [Knowledge Graphs](../concepts/graphs-and-reasoning.md), and local open-weight models (`kompile local-models`) — **[Walkthrough](./local-runtime-walkthrough.md)** |
| **Model Staging** | `kompile install model-staging` | `:8090` (`bin/kompile-model-staging`) | Standalone model download, format conversion (`ONNX`/`TF`/`Keras`/`GGUF`/`SafeTensors` → `.sdz`), quantization, and [Model Staging](/model-staging/) UI/API — **[Walkthrough](./model-staging-walkthrough.md)** |
| **Pipeline Serving** | `kompile install pipeline-serving` *(alias: `model-serving`)* | `bin/kompile-pipeline-serving` | Isolated execution worker for versioned [Unified Pipelines](../cli/pipelines.md) (`pipeline` MCP tool) — **[Walkthrough](./pipeline-serving-walkthrough.md)** |
| **Full Platform (`kompile-server`)** | `install.sh --variant full` | `:8080` (`bin/kompile-server`) + all personas | Full [Kompile Server](/server/) admin console, team channels, and external DB connectors (`pgvector`, Neo4j, Vespa) |

> [!TIP]
> **Running every sub-application in Docker Compose?** See **[Running All Kompile Sub-Applications](./docker.md#running-all-kompile-sub-applications-compose-companions-yml)** (`deploy/docker-compose/compose.companions.yml`) to launch `:8081` Web Chat, `:8082` Crawl Manager, `:8083` Contextual Intelligence, `:8084` Coding Tools, `:8090` Model Staging, and optional `:8080` Admin Console together.
>
> **Every companion can also be added directly via `install.sh`:**
> ```bash
> curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash -s -- --variant contextual-intelligence
> ```
> Valid companion variants are `contextual-intelligence`, `crawl-manager`, `local-runtime`, `model-staging`, and `pipeline-serving`. Overlay mode preserves your existing install, config, and credentials.

---

## Visual overview of Kompile sub-applications

Each Kompile sub-application runs as an independent, strictly isolated browser surface — and every app automatically discovers and links to sibling sub-applications in its header bar (**Start Graphs**, **Start Code**, **Start Models**).

### Web Harness & Chat (`:8081`)

![Kompile Web Harness multi-project workspace](/images/web-harness/workspace-landing.png)

*Multi-project chat workspace, bidirectional third-party CLI sessions, embedded PTY terminal, Dashboard & Cost, Processes & Subagents, Logs, Sources & Peers, Integrations, Channels, Built-In Evals, Models & Post-Training Studio, and Storage — see **[The Web Harness](../concepts/web-harness.md)** for all 14 step-by-step screenshots.*

### Contextual Intelligence (`:8083`)

![Kompile Contextual Intelligence Graph Explorer](/images/sub-apps/ci-explore.png)

*Interactive Knowledge Graph Explorer (`Explore`, `.kgraph`, `Ask & QA`, `Build`, `Ontology`, `Reasoning`, `Audit`, `Fact Sheets`) with node-type legends, live SSE refresh dock, and one-click companion launchers — see **[Walkthrough: Contextual Intelligence (`:8083`)](./contextual-intelligence-walkthrough.md)**.*

### Crawl Manager (`:8082`)

![Kompile Crawl Manager Unified Crawl-to-Graph Console](/images/sub-apps/crawl-manager-jobs.png)

*Dedicated managed crawl pool and ingestion console (`Crawl`, `Fact Sheets`, `Data`, `Graph`) with live encoder telemetry and multi-source crawl configuration — see **[Walkthrough: Crawl Manager (`:8082`)](./crawl-manager-walkthrough.md)**.*

### Coding Tools (`:8084`)

![Kompile Coding Tools Pull Requests and Conversation Reviews](/images/sub-apps/coding-tools-reviews.png)

*Dedicated engineering review surface for **Pull Requests**, **GitHub PRs**, **Drafts**, **Diff Index**, **Builds**, **Test Milestones**, **Script Runs**, **File Context**, **Git History**, and **Code Explorer** — see **[Coding Tools Overview](../coding/README.md)**.*

### Model Staging (`:8090`)

![Kompile Model Staging Dashboard](/images/sub-apps/staging-dashboard.png)

*Standalone model lifecycle manager for **Model Catalog**, **Download Model**, **Convert Model** (`ONNX` / `TensorFlow` / `Keras` / `GGUF` → `.sdz`), **Staging**, **Registry**, **Export/Import**, **Archives** (`.karch`), and **Experiments** — see **[Walkthrough: Model Staging (`:8090`)](./model-staging-walkthrough.md)**.*

---

## Quickstart 1: Contextual Intelligence (`:8083`)

Use **Contextual Intelligence** when you want a dedicated browser workspace and reasoning service for knowledge graphs, Fact Sheets, GraphRAG QA, OWL RL ontology entailment traces, entity extraction controls, and simulation — without running the full `:8080` admin console.

### 1. Install and launch

```bash
# 1. Install local-runtime if you haven't already (provides local graph/reasoning compute)
kompile install local-runtime

# 2. Install Contextual Intelligence
kompile install contextual-intelligence

# 3. Launch on http://localhost:8083
kompile web --app contextual-intelligence
# Shorthand alias:
kompile web --app ci
```

You can check status anytime with `kompile install contextual-intelligence --status`, run the launcher directly (`bin/kompile-contextual-intelligence`), or pass `--port <port>` to `kompile web --app contextual-intelligence`. See the full **[Contextual Intelligence Walkthrough](./contextual-intelligence-walkthrough.md)** for details.

### 2. Explore the Contextual Intelligence UI (`http://localhost:8083`)

- **`.kgraph` & Fuzzy Types (`/kgraph`)**: Discover and inspect portable `.kgraph` archives across Visual, Ontology, Logic, and Artifacts tabs, filter for **fuzzy multi-type** or **conflicted** entities, and click **Activate** so every page queries that archive.
- **Fact Sheets & Harness-Backed Sources (`/fact-sheets`)**: Add **file uploads**, **inline text**, **local paths**, **URLs**, or **live external connectors** (with connection tests), launch **harness-backed crawls** right from `:8083` (no Crawl Manager required), and **attach, fork, or export** portable `.kgraph` archives.
- **Graph Explorer (`/explore`) & GraphRAG QA (`/ask`)**: Browse entities, typed relations, provenance excerpts, and ask grounded multi-hop questions with supporting/contradicting evidence and citations.
- **Build (`/build`), Ontologies (`/ontology`), Reasoning (`/reasoning`) & Audit (`/audit`)**: Configure schema presets and extraction fallbacks, inspect OWL-RL entailment traces and conformance, run Datalog/PSL/MEBN/Bayesian queries, and run counterfactual simulations.
- **Live Refresh Dock & `/api/interop` Header Bar**: Real-time SSE updates when agents modify graphs in the background, plus a **Harness** settings pill and 1-click peer launchers (**Chat :8081**, **Code :8084**, **Crawl :8082**, **Models :8090**).

### 3. Use it from CLI Chat, Web Chat (`:8081`), and MCP

Once `:8083` is running, Kompile discovers it automatically — no manual wiring required:

- **Web Chat (`kompile chat --web` on `:8081`)**: Detects the running Contextual Intelligence server via `/api/service-endpoints`, surfaces a direct **Contextual Intelligence** navigation link in the shell header, and streams **live MCP reasoning traces** directly onto assistant messages whenever graph reasoning tools run.
- **CLI Chat & MCP (`kompile chat`, `kompile mcp-stdio`)**: Automatically routes graph reasoning, GraphRAG search (`graph_search`), extraction control (`graph_extraction`), and `ask_graph_*` / `graph_*` tools to `:8083`.

```bash
# Override the auto-detected Contextual Intelligence endpoint (e.g. a remote host)
export KOMPILE_CONTEXTUAL_INTELLIGENCE_URL=http://workstation.local:8083
```

Inside chat or MCP, activate `graph_query`, `graph_analysis`, or `graph_write` (via `activate_tools`) to use:

- `graph_search` — hybrid GraphRAG search over entities, relations, and neighborhoods
- `ask_graph_verify` / `ask_graph_query` / `ask_graph_explain` / `graph_reason` — grounded claim verification and derivation traces
- `graph_extraction` — inspect/update extraction config (`status`, `get_config`, `update_config`, `list_presets`, `apply_preset`, `list_models`, `get_fallback`, `update_fallback`, `extract`, `extract_and_persist`)

---

## Quickstart 2: Crawl Manager (`:8082`) & Shared Graph Authority

Use **Crawl Manager** when you want a dedicated ingestion service for large document folders, scheduled connector crawls, chunk/vector inspection, and persistent background enrichment jobs — instead of one-off folder-local CLI crawls.

### 1. Install and launch

```bash
# Downloads crawl-manager-<os>-<arch> for your platform
kompile install crawl-manager

# Launch Crawl Manager on http://localhost:8082
kompile web --app crawl-manager
# Shorthand alias:
kompile web --app crawl
```

### 2. Compose Crawl Manager (`:8082`) + Contextual Intelligence (`:8083`) + Slim Web Chat (`:8081`)

All three personas compose cleanly on the same machine or across hosts:

```mermaid
flowchart LR
    CHAT["Slim Web Chat Harness<br/>(:8081 · kompile chat --web)<br/>External links + live MCP traces"] -->|auto-detect / routes| CI["Contextual Intelligence<br/>(:8083 · kompile web --app ci)<br/>Graph Explorer, Fact Sheets, OWL RL, Extraction"]
    CHAT -->|auto-detect / crawl jobs| CRAWL["Crawl Manager<br/>(:8082 · kompile web --app crawl)<br/>Crawl Pool, Schedules, Ingestion"]
    CRAWL -->|"owns authority"| GM["Shared Graph-Matrix Authority<br/>(:8096)"]
    CI -->|"attaches when dataDir + indexPath match"| GM
```

- **Shared Graph-Matrix Authority (`:8096`)**: When Crawl Manager (`:8082`) and Contextual Intelligence (`:8083`) point at the same canonical `dataDir` and `indexPath`, Contextual Intelligence automatically attaches to Crawl Manager's live `:8096` graph-matrix authority rather than spawning a conflicting second subprocess. If Crawl Manager is not running, Contextual Intelligence cleanly falls back to managing its own local subprocess.
- **Clean separation from folder-local crawls**: Installing or running `:8082` does **not** hijack folder-local `local-runtime` crawls inside your project directories unless you explicitly target a Crawl Manager URL (`KOMPILE_CRAWL_MANAGER_URL` or `--url`).
- **Auto-detection**: The slim Web Chat UI (`:8081`) automatically surfaces a **Crawl Manager** link in the navigation shell when `:8082` is reachable.

```bash
# Override the auto-detected Crawl Manager endpoint
export KOMPILE_CRAWL_MANAGER_URL=http://workstation.local:8082
```

---

## Quickstart 3: Model Staging (`:8090`) & Pipeline Serving

### Model Staging (`:8090`)

Use **Model Staging** when you want a dedicated service to download, convert (`ONNX`, `TensorFlow`, `Keras`, `GGUF`, `SafeTensors` → `.sdz`), quantize, and stage models for local or distributed inference.

```bash
# Install the standalone Model Staging companion
kompile install model-staging

# Start on default port 8090
bin/kompile-model-staging
# Or verify staged models via HTTP
kompile-model-staging list
```

See the full **[Model Staging Guide](/model-staging/)** and **[Walkthrough: Model Staging (`:8090`)](./model-staging-walkthrough.md)** for conversion pipelines, REST endpoints, and UI workflows.

![Kompile Model Staging Model Catalog](/images/sub-apps/staging-catalog.png)

*Model Staging Catalog (`:8090`): browse encoders, rerankers, VLMs, and LLMs with one-click **Stage**, **Auto-Promote**, and **Auto-Optimization**.*

### Kourier (`:8085`)

Use **Kourier** when you graduate from a single interactive chat to asynchronous, scheduled, or multi-peer agent operations — combining a **Shared Inbox** (blocked & concluded agent event cards with triage and inline reply), **Calendar & Recurring Tasks** (`kourier` MCP tool), and one-click jump into persistent Web Harness (`:8081`) sessions.

```bash
kompile install kourier
kompile web --app kourier --daemon
```

See **[Gradual Onboarding: Level 2 (Kourier)](./gradual-onboarding.md#level-2-escalate-from-interactive-chat-to-async-operations-with-kourier-8085)** for the `Chat → Kourier → Graph-Based Grounding` progression.

### Coding Tools (`:8084`)

Use **Coding Tools** when you want a fast, dedicated browser review workspace over agent-attributed diffs, staged drafts, structural code search, build provenance, and test milestones — without opening the chat workspace or full server.

```bash
kompile install coding-tools
kompile web --app coding-tools
```

![Kompile Coding Tools Code Explorer and Impact Analysis](/images/sub-apps/coding-tools-code-explorer.png)

*Coding Tools (`:8084`): structural SQLite + FTS5 **Code Explorer**, **Pull Requests**, **Drafts**, **Diff Index**, and **Test Milestones**.*

### Pipeline Serving (`pipeline-serving`)

Use **Pipeline Serving** when you want isolated, request-scoped execution of `UnifiedPipelineDefinition` chains (OCR → chunking → embeddings → classification/extraction) invoked through the `pipeline` MCP tool or CLI pipeline runner.

```bash
# Install the standalone Pipeline Serving companion (alias: model-serving)
kompile install pipeline-serving

# Run directly or let Kompile's pipeline tool invoke the installed worker
bin/kompile-pipeline-serving --help
```

See **[Unified Pipelines](../cli/pipelines.md)** for authoring, validating, testing, and running pipeline definitions.

---

### Managing installed companions (`kompile list`, `kompile update`, `kompile uninstall`)

```bash
kompile list                           # show active distribution and installed companion overlays (--all for available)
kompile update                         # updates both the core distribution and installed companion overlays
kompile uninstall coding-tools         # remove an installed companion overlay cleanly
```

When **Coding Tools (`:8084`)** or **Contextual Intelligence (`:8083`)** is installed alongside the Web Harness (`:8081`), the top navigation bar surfaces a one-click **Start** pill when stopped and an external link when running — automatically matching the host your browser opened (so LAN and VPN browsers navigate seamlessly).

## How Automatic Discovery & Actionable Tool Hints Work

You do not need to memorize environment variables or edit config files to combine companions.

### Resolution order (`CompanionModuleDetector`)

Across `kompile chat`, `kompile mcp-stdio`, and `kompile chat --web` (`:8081`), companion endpoints are resolved in this exact order:

1. **Configuration property**: `-Dkompile.contextual-intelligence.url=...` / `-Dkompile.coding-tools.url=...` / `-Dkompile.crawl-manager.url=...`
2. **Environment variable**: `KOMPILE_CONTEXTUAL_INTELLIGENCE_URL` / `KOMPILE_CODING_TOOLS_URL` / `KOMPILE_CRAWL_MANAGER_URL`
3. **Managed configuration**: `contextualIntelligenceUrl` / `codingToolsUrl` / `crawlUrl` in your Kompile home (`~/.kompile/config/`) or project config (see **[Projects](./projects.md)**)
4. **Managed instance registry**: `~/.kompile/instances/` (written automatically when launched via `kompile web --app ...` or the Web Harness **Start** pill)
5. **Localhost default probe**: `http://localhost:8083` (Contextual Intelligence), `http://localhost:8084` (Coding Tools), and `http://localhost:8082` (Crawl Manager)

### Actionable hints when a companion isn't installed yet

If you or an AI agent invoke an optional tool (`graph_search`, `graph_extraction`, `ask_graph_verify`, `crawl_source`, `pipeline`, `model_runtime`, etc.) or call `activate_tools` on an optional group (`crawl`, `graph_query`, `graph_analysis`, `graph_write`) before its companion is installed or running, Kompile returns a clear, actionable message with the exact command to enable it — for example:

- `kompile install contextual-intelligence` followed by `kompile web --app contextual-intelligence`
- `kompile install crawl-manager` followed by `kompile web --app crawl-manager`
- `kompile install local-runtime` (for folder-local ML, RAG, and `.kgraph` reasoning without a server)
- `kompile install pipeline-serving` (for isolated `pipeline` execution)
- Or `--url <server-url>` to point at an existing remote Kompile instance

---

## Per-module walkthroughs (what it does, how it works, what it requires)

- **[Walkthrough: Contextual Intelligence (`:8083`)](./contextual-intelligence-walkthrough.md)** — Graph Explorer, Fact Sheets, GraphRAG QA (`/ask`), OWL RL entailment, entity extraction controls, and `:8096` shared authority wiring
- **[Walkthrough: Crawl Manager (`:8082`)](./crawl-manager-walkthrough.md)** — crawl pool, schedules, chunk/vector inspection, subprocess isolation, and shared `:8096` graph-matrix authority
- **[Walkthrough: Local Runtime (`local-runtime`)](./local-runtime-walkthrough.md)** — folder-local dense RAG, `.kgraph` reasoning, 18+ loaders, and local open-weight models with zero server
- **[Walkthrough: Model Staging (`:8090`)](./model-staging-walkthrough.md)** — HuggingFace downloads, `ONNX`/`TF`/`GGUF`/`SafeTensors` → `.sdz` conversion, 23-pass optimizer, PEFT/abliteration, and OpenAI `/v1` serving
- **[Walkthrough: Pipeline Serving (`pipeline-serving`)](./pipeline-serving-walkthrough.md)** — isolated execution of versioned `SequencePipeline`, `GraphPipeline`, `VLM_DOCUMENT`, and `CHAT_MODEL` pipelines

## Next steps

- **[Installation & Updates](./installation.md)** — full installer flags, release channels, offline mirrors, and manual downloads
- **[The Web Harness](../concepts/web-harness.md)** — how the slim `:8081` Chat UI integrates with `:8083` and `:8082` and streams live MCP reasoning traces
- **[Knowledge Graphs & Grounded Reasoning](../concepts/graphs-and-reasoning.md)** — folder-local `.kgraph` vs. Contextual Intelligence (`:8083`) vs. full server
- **[Kompile Companion Apps](/server/)** — how `:8080`, `:8081`, `:8082`, `:8083`, `:8084`, and `:8090` fit together
