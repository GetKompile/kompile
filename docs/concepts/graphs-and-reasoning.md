# Knowledge Graphs & Grounded Reasoning

Vector search finds paragraphs that *sound* similar to a question, but it breaks down on **large-scale messy data** — especially high-volume item and transaction domains like **e-commerce storefronts, marketplaces, logistics, procurement, invoices & AP/AR ledgers, and payment transaction feeds** where products, bundles, merchants, suppliers, purchase orders, invoices, settlements, and policy rules span thousands of spreadsheets, merchant feeds, PDFs, PIM/ERP exports, and emails with **ambiguous or overlapping types**. Plain retrieval cannot reconcile uncertain types across records, verify a multi-hop claim, weigh conflicting evidence, explain **why** a conclusion follows (or fails), run a counterfactual scenario, or evaluate a quantitative formula.

Kompile pairs hybrid retrieval with a **portable Knowledge Graph (`.kgraph`)**, first-class **type sorting (schemas, ontologies & fuzzy types)**, and a **[Hybrid Reasoning](./hybrid-reasoning.md)** stack — running both **folder-locally** (offline via `local-runtime` with zero server) and across **federated / companion deployments** — while leaving walkable **[Reasoning Traces](./reasoning-traces.md)** so every agent examines the proof chain and cites exact references without needing to write formal logic programs by hand.

> [!TIP]
> - **Starting from messy catalogs, e-commerce feeds, ERP exports, or high-volume item data?** Read **[Data Wrangling & Messy Catalogs](/getting-started/data-wrangling-and-logistics)** first.
> - **Want the mathematical and conceptual framework behind the reasoning engines?** Read **[Hybrid Reasoning](./hybrid-reasoning.md)** and **[Reasoning Traces & Explainability](./reasoning-traces.md)**.
> - **Want a step-by-step hands-on tutorial?** Follow **[Walkthrough: Crawling PDFs & Querying Knowledge Graphs](/getting-started/pdf-crawl-graph-walkthrough)** to crawl text-native and scanned PDFs and run graph verification and reasoning queries.

---

## 1. The golden path (no formal logic required)

Most agents and users only need five MCP operations:

1. **Load data into the graph**:
   - Crawl a file, folder, URL, or text snippet with `crawl_source` (automatically extracts entities, relations, provenance chunks, and projects them into the knowledge base), **or**
   - Import an existing `.kgraph` bundle with `graph_import`, **or**
   - Project your repository's symbol graph via `kompile code-index`.
2. **Discover the vocabulary**:
   - Call `knowledge_graph action=list_predicates` or `graph_reasoning_query operation=SCHEMA` to see exact relation names and entity types with counts.
3. **Verify a claim before stating it**:
   - Call `ask_graph_verify atom="worksFor(Alice, Acme)"` → returns `SUPPORTED`, `REFUTED`, or `UNKNOWN`, a calibrated confidence score in $[0, 1]$, and the supporting or counter evidence.
   - Supports point-in-time verification via `asOf` (server) or `validAt` (local valid-time filter).
4. **Query patterns, paths & explanations**:
   - **Pattern query**: `ask_graph_query conjuncts=[{"predicate":"worksFor","args":["?x","Acme"]}]` (prefix variables with `?`).
   - **One-call entity/fact explanation**: `graph_reason target="worksFor(Alice, Acme)"` (verifies a fact) or `graph_reason target="Alice"` (describes an entity with evidence, learned scores, and trace).
   - **Deep derivation tree**: `ask_graph_explain atom="worksFor(Alice, Acme)"` shows which rules fired and which observed facts produced the verdict.
5. **Run unified structural, counterfactual, or formula queries**:
   - Call `graph_reasoning_query` with one of its 21 typed operations (discoverable via `operation=CAPABILITIES`):

| Category | `graph_reasoning_query` Operations |
|---|---|
| **Discovery & Search** | `CAPABILITIES`, `OVERVIEW`, `SCHEMA`, `SEARCH`, `RELATIONS`, `DESCRIBE`, `NEIGHBORS`, `FACTS`, `SIMILAR`, `RANK` |
| **Traversal & Time** | `PATH` (shortest path between two entities), `TIMELINE` (time-ordered events) |
| **Verification & Trace** | `VERIFY`, `WHY` (why a relation holds), `WHY_NOT` (why it fails and what would change it) |
| **Quantitative Models** | `MODELS` (discover executable formulas), `CALCULATE`, `SCENARIO` (apply counterfactual interventions), `SOLVE_TARGET` (goal-seek an input to hit a target measure) |
| **Graph Bundle Assets** | `ASSETS` (vector layers & weight maps), `ARTIFACT` (inspect named attached artifacts) |

---

## 2. How the hybrid reasoning stack fits together

Kompile combines **symbolic logic, ontologies, probabilistic graphical models, neural graph embeddings, and quantitative formulas** over one shared graph representation (see **[Hybrid Reasoning](./hybrid-reasoning.md)** for the full mathematical formulation):

| Engine / Layer | What It Does | Primary MCP Tool(s) |
|---|---|---|
| **Ontologies & Fuzzy Types** | Imports and exports OWL/Turtle ontologies, bridges type schemas to class hierarchies, runs **OWL-RL entailment**, and carries first-class **fuzzy type memberships** across deductive, soft-logic, and probabilistic reasoning. | `knowledge_graph`, `graph_reasoning_query` |
| **Crisp Logic & Truth Maintenance (Datalog + FOL + TMS)** | Materializes derived facts from declarative rules, maintains walkable derivation trees, tracks explicit negative evidence, and updates dependent conclusions when facts are asserted or retracted. | `ask_graph_query`, `ask_graph_verify`, `ask_graph_explain`, `ask_graph_assert`, `ask_graph_retract` |
| **Probabilistic Soft Logic (PSL / HL-MRF)** | Runs bounded convex MAP inference over portable weighted soft-logic rules to produce continuous truth values in $[0, 1]$ and counterfactual updates with explicit `evidence` clamping. | `graph_psl` |
| **Probabilistic & Causal Networks (MEBN + Bayes)** | **MEBN** (`ask_graph_mebn`) evaluates learned Multi-Entity Bayesian Network theories around an anchor entity with optional `evidence` conditioning. **`graph_bayes`** builds structural Bayesian networks from graph topology and supports `mpe`, `sensitivity`, and `whatif` queries. Server deployments also support `causal:<event>` attribution in `graph_reason`. | `ask_graph_mebn`, `graph_bayes`, `graph_reason` |
| **Subjective Logic Opinions** | Tracks belief, disbelief, uncertainty, and base rate $(b, d, u, a)$ instead of collapsing conflicting evidence into a single opaque float — rendered to agents as plain-English support, counter-evidence, and uncertainty. | `ask_graph_verify`, `ask_graph_explain_fused`, `ask_graph_claim` |
| **Knowledge Graph Embeddings (KGE)** | Trains **TransE / RotatE** triple-scoring vectors during crawl learning for link prediction and entity similarity alongside dense semantic vector layers. | `graph_embeddings`, `graph_reasoning_query` (`SIMILAR`/`RANK`) |
| **Quantitative Formulas** | Evaluates graph-resident mathematical models with baseline vs. intervention comparisons (`SCENARIO`) and bounded goal-seeking (`SOLVE_TARGET`) — deterministic formula execution, never arbitrary code execution. | `graph_reasoning_query` (`MODELS`/`CALCULATE`/`SCENARIO`/`SOLVE_TARGET`) |
| **Graph Analytics & Process Mining** | Computes PageRank, betweenness centrality, community detection, temporal forecasts, graph simulations, structured aggregations, and event-log process mining. | `graph_centrality`, `graph_forecast`, `graph_simulate`, `graph_aggregate`, `process_mining` |

---

## 3. Portable `.kgraph` bundles: storage vs. execution

Every Kompile knowledge graph can be stored, versioned, and moved as a self-contained **`.kgraph` archive**:

```text
project.kgraph
├── manifest                                     # Format metadata, counts, ontology source & inventory
├── entities & relations                         # Entities (including multi-types & fuzzy types) and typed edges
├── weights & opinions                           # Learned rule weights & Subjective Logic opinions
├── vector layers                                # Dense semantic & KGE vector layers
└── attached reasoning artifacts
    ├── ontology (OWL/Turtle)                    # Declared ontology axioms (via bind_ontology)
    ├── canonical type schema                    # Crawl-derived type schema
    ├── soft-logic program & rule weights        # Portable PSL/HL-MRF program and weights
    ├── MEBN probabilistic theory                # Learned Multi-Entity Bayesian Network fragments
    └── KGE embeddings                           # Trained TransE/RotatE model
```

**Storage is distinct from active execution**:
- Exporting a `.kgraph` via `graph_export` packages facts, provenance, opinions, ontologies, and learned reasoning artifacts into a single portable file that can be moved across machines or synced across peers.
- Every loaded artifact reports an explicit readiness state — **`ACTIVE`**, **`INSPECTION_ONLY`**, or **`INVALID`** (for example if an attached index snapshot is stale). Kompile never silently substitutes cosine similarity for a missing KGE model or fabricates a missing probabilistic theory.

---

## 4. Three deployment tiers: folder-local vs. Contextual Intelligence companion vs. full server

| Aspect | Folder-Local (`local-runtime`, no server) | Contextual Intelligence Companion (`:8083`) | Full Kompile Server (`:8080` / `:8082` / `:8083`) |
|---|---|---|---|
| **Install & launch** | `kompile install local-runtime` | `kompile install contextual-intelligence` → `kompile web --app contextual-intelligence` | `install.sh --variant full` → `kompile project open .` |
| **Footprint** | Self-contained local companion add-on | Dedicated local companion web app; automatically uses `local-runtime` when installed | Full multi-persona local server stack |
| **Browser UI** | None (CLI & MCP tools only) | Dedicated web workspace: Graph Explorer, Fact Sheets, GraphRAG QA (`/ask`), Ontologies & OWL-RL Entailment Traces, Entity Extraction Controls, PSL/MEBN/FOL Reasoning, Simulation | All personas including Admin Console (`:8080`) and Crawl Manager (`:8082`) |
| **Storage & Authority** | `.kompile/graph.kgraph` in the project directory | Shares the project's local graph store with Crawl Manager (`:8082`) when pointed at the same workspace | Dedicated managed graph store and optional external graph database |
| **Query, Extraction & Verification** | `graph_reason` and `ask_graph_verify` run offline over the stored graph; `graph_psl` and `ask_graph_mebn` execute archived models locally; case/style-insensitive predicate matching | Live reasoning, `graph_search` (GraphRAG), `graph_extraction` (presets, models, fallbacks), live MCP reasoning traces streamed into Web Chat (`:8081`), exact predicate names | Full live inference, `causal:<event>` attribution, multi-user fact sheets, scheduled/clustered crawls, and `.kproject` archive export |

See **[Modular Companion Apps Quickstart](../getting-started/companion-modules.md)** for a 2-minute walkthrough of pairing Contextual Intelligence (`:8083`) with the CLI/Web Harness (`:8081`) and Crawl Manager (`:8082`).

---

## 5. Live frontier-model benchmark highlights (118 suites across 11 domains)

Evaluated head-to-head on the exact same frontier model (**Claude Opus 5.5**, low thinking effort, **112 RAG/Graph/OfficeQA suites** [`1,380+` live cases] + **6 full-dataset AI Agent Memory suites** [`2,566` live cases] = **118 total live benchmarks**, **0 runtime errors**), Kompile's hybrid reasoning and retrieval stack delivers consistent gains over both raw frontier prompting and standard chunk-only RAG:

| Workload Pattern | Recommended Kompile Mode | Headline Result (Same Model: Claude Opus 5.5) |
|---|---|---|
| **Strict grounded verification & poison resistance** | `.kgraph` + `ask_graph_verify` / `ask_graph_query` (symbolic KB verification) | **Multi-Domain Grounding (20 cases):** Raw Opus `0.100` (`16.7%` abstention) → **`0.863`** (**`+76.3 pp`**, **`100%` abstention (12/12)**, **`0.000` fabrication**); **`RGB Counterfactual`:** `0.942` (**`0/16` poisoned**) |
| **Knowledge Graph QA & multi-hop bridging** | `.kgraph` + 2-hop semantic PPR (`graph_search`) + KB agent loop | **RoG-CWQ & RoG-WebQSP (`2K+` entities):** **`0.738`** / **`0.547`** (**`+17.0 pp` / `+9.4 pp` ABOVE oracle**, `5/27/0` W/T/L); **MuSiQue:** `0.000` → `0.425` (RAG) → **`0.675`** (Graph RAG) → **`0.883`** (KB agent); **MuSiQue-Hard v2:** **`3hop 1.000`** (`+50.0 pp` vs. RAG) |
| **Financial filings, messy tables & exact rollups** | Deterministic table-to-graph extraction + ontology typing + `graph_aggregate` | **WikiTableQuestions & FinQA:** **`1.000` (12/12)** beating oracle; **BizBench SEC-NUM:** **`0.938`** (`+18.8 pp` above oracle); **ChartQA:** **`0.813`** (`+6.3 pp` above oracle); **DocFinQA (`16,553` entities):** KB agent `0.583` (`+16.7 pp` vs. RAG) |
| **Deductive logic, legal contracts & multilingual** | Header-preserving chunking + lexical `knowledge_search` + KB agent loop | **ProofWriter D5 / FOLIO / LogiQA / ROPES:** `0` losses vs. oracle (`LogiQA +12.5 pp` above oracle); **LegalBench CUAD / MAUD / LEDGAR:** `1.000` (`MAUD +16.7 pp` above oracle); **18-language / 11-script QA:** `100%` Rank #1 retrieval (`48/48`); **RAGBench 8-domain mean:** `0.427` → **`0.802`** (`> oracle 0.781`) |

See the full 118-suite scoreboard, 11-domain findings, and mode-selection decision matrix in **[Graph & Grounded RAG Benchmarks →](./graph-benchmarks.md)** (plus **[Long-Term Memory Benchmarks →](./memory-benchmarks.md)**).

> [!NOTE]
> **Benchmark Disclaimer (`2026-12-17` Baseline):** The figures above reflect a dated single-model baseline (**Claude Opus 5.5**, low thinking effort + **Claude Haiku** semantic extractor) over stratified `N = 4–20` RAG/Graph slices (`1,380+` live cases) and full-dataset `LongMemEval-S` / `LoCoMo` memory runs (`0` runtime errors). Public benchmark gains do not guarantee identical scores on private corpora or other models — evaluate on your own data and model before locking production presets.

---

## Next steps

- **[Hybrid Reasoning](./hybrid-reasoning.md)** — the mathematical and conceptual framework uniting deductive logic, ontologies, fuzzy types, PSL, MEBN/Bayes, Subjective Logic, QBAF, and quantitative models
- **[Reasoning Traces & Explainability](./reasoning-traces.md)** — unified proof trees, 11 step kinds, PSL rule forces, QBAF rebuttals, gap analysis, and W3C PROV export
- **[Ontologies, Type Schemas & Fuzzy Types](./ontologies-and-type-schemas.md)** — type schemas, OWL-RL ontologies, fuzzy memberships, and conformance checking
- **[Knowledge Graphs: Schema, Extraction & Named Graphs](./knowledge-graphs.md)** — entity/relationship extraction, resolution, and named graph hierarchies
- **[Fact Sheets](./fact-sheets.md)** — scoping crawls, graphs, and retrieval queries by domain
- **[Portable Knowledge Bases](./portable-knowledge-bases.md)** — packaging full `.kproject` snapshots with checksum verification
- **[Graph CLI Commands](../cli/graph-commands.md)** — `kompile graph ...` terminal commands
