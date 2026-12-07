# Modular Companion Apps Quickstart

Kompile installs by default as a slim, zero-ML **`cli-harness`** (terminal chat, MCP server, LSP/code index, and the slim Web Harness on **`:8081`**). You never have to install the full enterprise server just to browse a knowledge graph, schedule crawls, stage models, or serve pipelines.

Instead, every capability ships as an independent **companion overlay** that you can add to an existing `cli-harness` install with a single `kompile install <component>` command — and remove or upgrade independently.

---

## Which component do I need?

| Component | Install Command | Default Port / Binary | Packaging & Core Requirements | What It Gives You & Walkthrough |
|---|---|---|---|---|
| **Slim CLI & Web Harness** *(default)* | `install.sh` / `install.ps1` | `kompile` / `:8081` (`kompile chat --web`) | Slim native binary (or portable `any` JVM); zero ML | Interactive coding harness, MCP stdio server, multi-project Web Chat UI, embedded terminal, LSP, Enforcer, Judge, subagents, peers |
| **Contextual Intelligence** | `kompile install contextual-intelligence` | `:8083` (`kompile web --app contextual-intelligence`) | Backend-agnostic `any` archive; requires Java 21 + local ND4J backend (`local-runtime` or `lib/backends/*` via `-Dloader.path`) | Dedicated Graph Explorer, Fact Sheets, GraphRAG QA (`/ask`), Ontologies & OWL RL Entailment Traces, Entity Extraction Controls, PSL/MEBN/FOL Reasoning, Simulation — **[Walkthrough](./contextual-intelligence-walkthrough.md)** |
| **Crawl Manager** | `kompile install crawl-manager` | `:8082` (`kompile web --app crawl-manager`) | Platform-specific archive (CPU `nd4j-native` included); requires Java 21 | Managed document & connector crawl pool, ingestion/indexing UI, schedules, chunk/vector inspection, and live Graph-Matrix authority (`:8096`) — **[Walkthrough](./crawl-manager-walkthrough.md)** |
| **Local ML Runtime** | `kompile install local-runtime` | In-process library (`lib/kompile-local-runtime.jar`) | Hardware-matched (CPU / CUDA / ZLUDA / MPS / Vulkan); requires Java 21 | Folder-local embeddings, dense RAG, OCR/VLMs, local `.kgraph` extraction, and local GGUF LLM inference (`kompile local-models`) — **[Walkthrough](./local-runtime-walkthrough.md)** |
| **Model Staging** | `kompile install model-staging` | `:8090` (`bin/kompile-model-staging`) | Platform-specific archive (CPU `nd4j-native` included); requires Java 21 | Standalone model download, `ONNX`/`TF`/`Keras`/`GGUF`/`SafeTensors` → `.sdz` conversion, quantization, and model registry UI/API — **[Walkthrough](./model-staging-walkthrough.md)** |
| **Pipeline Serving** | `kompile install pipeline-serving` *(alias: `model-serving`)* | `bin/kompile-pipeline-serving` | Platform-specific archive (CPU `nd4j-native` included); requires Java 21 | Request-scoped isolated execution worker for `UnifiedPipelineDefinition` chains (`pipeline` MCP tool) — **[Walkthrough](./pipeline-serving-walkthrough.md)** |
| **Full Platform (`kompile-server`)** | `install.sh --variant full` | `:8080` (`bin/kompile-server`) + all personas | Full multi-process distribution (includes bundled Java runtime) | Admin console (`/data`, `/developer`, `/agents`, `/enforcer`, GPU/subprocess ops), team channels, external DB connectors (`pgvector`, Neo4j, Vespa) |

> [!TIP]
> **Every companion can also be overlaid directly via `install.sh`:**
> ```bash
> curl -fsSL https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh | bash -s -- --variant contextual-intelligence
> ```
> Valid companion variants are `contextual-intelligence`, `crawl-manager`, `local-runtime`, `model-staging`, and `pipeline-serving`. Overlay mode preserves your existing `cli-harness` install, config, and credentials.

---

## Quickstart 1: Contextual Intelligence (`:8083`)

Use **Contextual Intelligence** when you want a dedicated browser workspace and HTTP reasoning engine for knowledge graphs, Fact Sheets, GraphRAG QA, OWL RL ontology entailment traces, entity extraction controls, and simulation — without running the full `:8080` admin console.

### 1. Install and launch

```bash
# Downloads the backend-agnostic contextual-intelligence-any archive (~245 MB)
kompile install contextual-intelligence

# Check installation status at any time
kompile install contextual-intelligence --status

# Launch the Contextual Intelligence web app on http://localhost:8083
kompile web --app contextual-intelligence
# Shorthand alias:
kompile web --app ci
```

You can also run the installed launcher directly (`bin/kompile-contextual-intelligence`) or pass `--port <port>` to `kompile web --app contextual-intelligence`.

> [!NOTE]
> **Local ND4J backend requirement:** Contextual Intelligence ships as a backend-agnostic `PropertiesLauncher` archive without ND4J native binaries baked in. To run it locally, install `local-runtime` (`kompile install local-runtime`) or run inside a `full` distribution with `lib/backends/*` — `kompile web --app contextual-intelligence` automatically wires `lib/kompile-local-runtime.jar` onto `-Dloader.path`. See the full **[Contextual Intelligence Walkthrough](./contextual-intelligence-walkthrough.md)** for details.

### 2. Explore the Contextual Intelligence UI (`http://localhost:8083`)

- **Graph Explorer & Fact Sheets**: Browse entities, typed relations, provenance excerpts, and fact sheets (moved out of the slim `:8081` chat harness to keep chat fast and lightweight).
- **GraphRAG QA (`/ask`)**: Ask grounded questions over your knowledge graph and inspect supporting/contradicting passages and citations.
- **Ontologies & OWL RL Entailment**: Inspect TBox/ABox rules, conformance checks, derivation trees, and OWL RL entailment traces.
- **Entity Extraction Controls**: Configure domain schema presets, multi-agent extraction strategies, extraction models, and timeout/provider fallback policies.
- **Reasoning & Simulation**: Run PSL, MEBN, Bayesian, and counterfactual graph simulations, inspect KB weights, and run batch verification.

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
curl http://localhost:8090/api/staging/models
```

See the full **[Model Staging Guide](../model-staging/README.md)** for conversion pipelines, REST endpoints, and UI workflows.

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

## How Automatic Discovery & Actionable Tool Hints Work

You do not need to memorize environment variables or edit config files to combine companions.

### Resolution order (`CompanionModuleDetector`)

Across `kompile chat`, `kompile mcp-stdio`, and `kompile chat --web` (`:8081`), companion endpoints are resolved in this exact order:

1. **JVM system property**: `-Dkompile.contextual-intelligence.url=...` / `-Dkompile.crawl-manager.url=...`
2. **Environment variable**: `KOMPILE_CONTEXTUAL_INTELLIGENCE_URL` / `KOMPILE_CRAWL_MANAGER_URL`
3. **Managed configuration**: `contextualIntelligenceUrl` / `crawlUrl` in `~/.kompile/config/` or `<project>/config/`
4. **Managed instance registry**: `~/.kompile/instances/` (written automatically when launched via `kompile web --app ...`)
5. **Localhost default probe**: `http://localhost:8083` (Contextual Intelligence) and `http://localhost:8082` (Crawl Manager)

### Actionable hints when a companion isn't installed yet

If you or an AI agent invoke an optional tool (`graph_search`, `graph_extraction`, `ask_graph_verify`, `crawl_source`, `pipeline`, `model_runtime`, etc.) or call `activate_tools` on an optional group (`crawl`, `graph_query`, `graph_analysis`, `graph_write`) before its companion is installed or running, Kompile returns a clear, actionable message with the exact command to enable it — for example:

- `kompile install contextual-intelligence` followed by `kompile web --app contextual-intelligence`
- `kompile install crawl-manager` followed by `kompile web --app crawl-manager`
- `kompile install local-runtime` (for folder-local ML, RAG, and `.kgraph` reasoning without a server)
- `kompile install pipeline-serving` (for isolated `pipeline` execution)
- Or `--url <server-url>` to point at an existing remote Kompile instance

---

## Per-module walkthroughs (what it does, how it works, what it requires)

- **[Walkthrough: Contextual Intelligence (`:8083`)](./contextual-intelligence-walkthrough.md)** — Graph Explorer, Fact Sheets, GraphRAG QA (`/ask`), OWL RL entailment, entity extraction controls, and `-Dloader.path` / `:8096` shared authority wiring
- **[Walkthrough: Crawl Manager (`:8082`)](./crawl-manager-walkthrough.md)** — crawl pool, schedules, chunk/vector inspection, subprocess isolation, and shared `:8096` graph-matrix authority
- **[Walkthrough: Local Runtime (`local-runtime`)](./local-runtime-walkthrough.md)** — hardware-matched folder-local dense RAG, `.kgraph` reasoning, 18+ loaders, and local GGUF LLMs with zero server
- **[Walkthrough: Model Staging (`:8090`)](./model-staging-walkthrough.md)** — HuggingFace downloads, `ONNX`/`TF`/`GGUF`/`SafeTensors` → `.sdz` conversion, 23-pass optimizer, PEFT/abliteration, and OpenAI `/v1` serving
- **[Walkthrough: Pipeline Serving (`pipeline-serving`)](./pipeline-serving-walkthrough.md)** — isolated execution of versioned `SequencePipeline`, `GraphPipeline`, `VLM_DOCUMENT`, and `CHAT_MODEL` pipelines

## Next steps

- **[Installation & Updates](./installation.md)** — full installer flags, release channels, offline mirrors, and manual downloads
- **[The Web Harness](../concepts/web-harness.md)** — how the slim `:8081` Chat UI integrates with `:8083` and `:8082` and streams live MCP reasoning traces
- **[Knowledge Graphs & Grounded Reasoning](../concepts/graphs-and-reasoning.md)** — folder-local `.kgraph` vs. Contextual Intelligence (`:8083`) vs. full server
- **[App Persona Boundary](../architecture/app-persona-boundary.md)** — exact module and endpoint separation across `:8080`, `:8081`, `:8082`, and `:8083`
