# Walkthrough: Contextual Intelligence (`:8083`)

**Contextual Intelligence** (`kompile-app-contextual-intelligence`) is Kompile's dedicated standalone web application and HTTP reasoning service for **knowledge graphs, Fact Sheets, GraphRAG QA, OWL RL ontologies & entailment traces, entity extraction controls, probabilistic/logical reasoning, and graph simulation** — running on port **`:8083`**.

Use it when you want a full browser workspace and live reasoning API over your knowledge graphs without installing or exposing the `:8080` admin console.

---

## 1. What it does

Contextual Intelligence gives both humans (via its Angular SPA) and AI agents (via CLI Chat, Web Chat, and MCP) a unified graph-reasoning surface:

| UI Route (`http://localhost:8083/#/…`) | Purpose |
|---|---|
| **`/explore`** *(aliases: `/graph`, `/knowledge-graph`)* | Interactive **Graph Explorer** for browsing entities, typed relationships, neighborhoods, provenance excerpts, and graph structure |
| **`/ask`** | **GraphRAG QA** — ask grounded questions over the knowledge graph and inspect supporting evidence, counter-evidence, and citations |
| **`/fact-sheets`** *(alias: `/knowledge`)* | Browse, organize, and inspect domain **Fact Sheets** and notes (moved out of the slim `:8081` chat harness so chat stays lightweight) |
| **`/build`** | **Entity Extraction & Build Controls** — configure schema modes (`NONE`/`LENIENT`/`STRICT`), domain presets, extraction models, timeout/provider fallback policies, and direct multi-agent extraction |
| **`/ontology`** | **Ontologies & OWL RL Entailment** — inspect OWL/Turtle TBoxes, schema conformance, derivation trees, and OWL RL entailment traces |
| **`/reasoning`** *(deep-link: `/grounding`)* | **Probabilistic & Logical Reasoning** — run Datalog/FOL/TMS, PSL, MEBN, Bayesian queries, KB weight inspection, and batch claim verification |
| **`/audit`** & **`/graph-simulator`** | **Audit & Counterfactual Simulation** — inspect grounding audits, opinion distributions, and run what-if graph simulations |

**Deliberately excluded from its classpath** (enforced by `ContextualIntelligencePersonaBoundaryTest`): `/chat`, `/crawl`, `/developer`, `/agents`, `/enforcer`, and admin infrastructure ops. Those live on `:8081`, `:8082`, and `:8080`.

---

## 2. How it works

```mermaid
flowchart LR
    USER["Browser (:8083)\n/explore /ask /fact-sheets\n/build /ontology /reasoning /audit"] --> CI["kompile-contextual-intelligence (:8083)\nBackend-agnostic PropertiesLauncher JAR"]
    CHAT["Slim CLI / Web Chat (:8081)\n& kompile mcp-stdio"] -->|"CompanionModuleDetector\nauto-detects :8083\n+ live MCP reasoning traces"| CI
    LR["local-runtime\n(lib/kompile-local-runtime.jar)"] -.->|"-Dloader.path\n(ND4J native backend)"| CI
    CI -->|"Attaches when dataDir + indexPath match"| GM["Shared Graph-Matrix Authority (:8096)\n(owned by Crawl Manager :8082)"]
    CI -->|"Fallback if :8082 is not running"| SUB["Local Graph Subprocess\n(--subprocess=...)"]
```

1. **Backend-agnostic packaging (`PropertiesLauncher`)**: Unlike platform-specific distributions, Contextual Intelligence ships as a single cross-platform **`contextual-intelligence-any`** archive (`lib/kompile-contextual-intelligence.jar` + `bin/kompile-contextual-intelligence`) with zero ND4J native binaries baked in. At launch, `kompile web --app contextual-intelligence` automatically places `lib/kompile-local-runtime.jar` (or `lib/backends/*` from a full dist) onto `-Dloader.path`.
2. **Automatic discovery by CLI, MCP & Slim Web Chat (`:8081`)**: `CompanionModuleDetector` resolves Contextual Intelligence in order: `-Dkompile.contextual-intelligence.url` → `KOMPILE_CONTEXTUAL_INTELLIGENCE_URL` → managed config (`contextualIntelligenceUrl`) → `~/.kompile/instances/` → localhost probe (`http://localhost:8083`). When `:8083` is running:
   - Slim Web Chat (`:8081`) adds a **Contextual Intelligence** external link in the top navigation shell (`AppShellComponent`) via `/api/service-endpoints`.
   - Graph reasoning MCP calls (`graph_search`, `graph_extraction`, `ask_graph_verify`, `ask_graph_query`, `ask_graph_explain`, `graph_reason`) route to `:8083` and stream **live MCP reasoning traces** directly onto assistant messages in Web Chat.
3. **Shared Graph-Matrix Authority (`:8096`)**: When Contextual Intelligence (`:8083`) and Crawl Manager (`:8082`) point at the same canonical `dataDir` and `indexPath`, Contextual Intelligence attaches to Crawl Manager's live `:8096` graph-matrix authority instead of spawning a duplicate subprocess. If `:8082` is not running, `:8083` cleanly manages its own local subprocess.

---

## 3. What it requires

| Requirement | Status | Details |
|---|---|---|
| **Kompile `cli-harness`** | **Required** | Installed via `install.sh` / `install.ps1` (provides `kompile install` and `kompile web`) |
| **Java 21 runtime** | **Required** | Host JDK 21, Kompile-managed JDK, or `full` dist `runtime/` (the companion overlay does not bundle a JRE) |
| **ND4J compute backend (`local-runtime` or `lib/backends/*`)** | **Required for local runtime** | `ContextualIntelligenceApplication` loads its ND4J compute backend from `lib/kompile-local-runtime.jar` (`kompile install local-runtime`) or `lib/backends/*` via `-Dloader.path` |
| **Memory & disk** | **Recommended** | ≥ 4 GB RAM (8 GB+ for larger graphs or dense embeddings; override heap with `KOMPILE_CI_HEAP=8g`) and ~250 MB disk for the overlay archive |
| **Port `8083`** | **Default** | Configurable via `kompile web --app contextual-intelligence --port <port>` |
| **LLM provider credentials (or local model)** | **Optional** | Needed only for LLM-driven entity extraction (`graph_extraction action=extract`), GraphRAG answer synthesis (`/ask`), or chat-backed extraction presets |
| **Crawl Manager (`:8082`)** | **Optional** | Pair when you want scheduled/batch ingestion sharing the `:8096` graph-matrix authority |

---

## 4. Hands-on walkthrough

### Step 1: Install `local-runtime` and `contextual-intelligence`

```bash
# 1. Ensure you have a local ND4J backend installed (auto-detects CPU/CUDA/ZLUDA/MPS/Vulkan)
kompile install local-runtime

# 2. Install the backend-agnostic Contextual Intelligence overlay
kompile install contextual-intelligence

# 3. Verify installation status
kompile install contextual-intelligence --status
```

*(Air-gapped or custom mirror? Pass `--url <mirror-url>` or `--local /path/to/kompile-contextual-intelligence.jar`.)*

### Step 2: Launch Contextual Intelligence on `:8083`

```bash
# Launches on http://localhost:8083, wires -Dloader.path automatically, and opens your browser
kompile web --app contextual-intelligence
# Short alias:
kompile web --app ci

# Headless / custom port:
kompile web --app ci --port 8083 --no-open
```

Verify readiness from another terminal:

```bash
curl -s http://localhost:8083/api/setup/status
```

### Step 3: Explore the UI and inspect extraction presets

Open `http://localhost:8083`:

1. **`/explore`** — inspect entities, relations, neighborhoods, and source provenance excerpts.
2. **`/build`** — view active entity/relationship extraction settings, choose a domain schema preset, and configure model/timeout fallback policies.
3. **`/ontology`** — inspect declared OWL/Turtle rules, conformance reports, and OWL RL entailment traces.
4. **`/ask`** — ask a grounded question and inspect the supporting and contradicting evidence returned alongside the answer.

### Step 4: Connect automatically from CLI Chat, Web Chat (`:8081`), or MCP

With `:8083` running, start the slim Web Harness or terminal chat in your project directory:

```bash
kompile chat --web    # Starts slim Chat UI on :8081 — shows a "Contextual Intelligence" link automatically
```

Try these prompts in chat (the agent activates `graph_query` / `graph_write` on demand via `activate_tools`):

- **Search & verify**: *"Use `graph_search` to find entities related to payment settlement, then run `ask_graph_verify` and `ask_graph_explain` on the main ownership relationship."*
- **Inspect or adjust extraction**: *"Check `graph_extraction action=status` and `action=list_presets`, then preview multi-agent extraction (`action=extract`) on this paragraph before persisting anything."*

In Web Chat (`:8081`), expand the **reasoning trace** panel streamed directly onto the assistant reply to see each graph query, rule derivation, and verdict inline.

### Step 5: Point at a remote Contextual Intelligence server (optional)

If Contextual Intelligence runs on a shared workstation or server, you do not need to install `local-runtime` or `:8083` on your laptop — just set the URL:

```bash
export KOMPILE_CONTEXTUAL_INTELLIGENCE_URL=http://workstation.local:8083
kompile chat --web
```

---

## 5. Troubleshooting

- **`Contextual Intelligence requires a local ND4J backend`**: Run `kompile install local-runtime` first (or pass `-Dloader.path=/path/to/kompile-local-runtime.jar` when running `bin/kompile-contextual-intelligence` directly).
- **Port `8083` already in use**: Launch on a different port (`kompile web --app ci --port 8084`) and export `KOMPILE_CONTEXTUAL_INTELLIGENCE_URL=http://localhost:8084`.
- **Two graph subprocesses competing on disk**: Make sure Contextual Intelligence (`:8083`) and Crawl Manager (`:8082`) point at the same canonical `dataDir` and `indexPath` so `:8083` attaches to `:8082`'s `:8096` authority cleanly.

## Next steps

- **[Walkthrough: Crawl Manager (`:8082`)](./crawl-manager-walkthrough.md)** — pair scheduled/batch ingestion with `:8083` over the shared `:8096` graph-matrix authority
- **[Knowledge Graphs & Grounded Reasoning](../concepts/graphs-and-reasoning.md)** — deep dive into OWL-RL, Datalog, PSL, MEBN, KGE, and `.kgraph` portability
- **[App Persona Boundary](../architecture/app-persona-boundary.md)** — exact controller and module separation across `:8080`, `:8081`, `:8082`, and `:8083`
